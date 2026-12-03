import type { CleanupClient } from './cleanup';
import { repairSentenceBoundary, resolveTimeBacktrack } from './backtrack';
import { type FlowConfig, resolveTone } from './config';
import { classifyError, friendlyMessage } from './errors';
import { isClearAlready } from './fastpath';
import type { GatewayCleaned } from './stt';
import { escapeHtml, hasMarkup, markdownToHtml, markdownToPlain } from './format';
import { guardOutput, stripNoiseTags } from './guard';
import {
  buildSystemPrompt,
  buildUserMessage,
  TRANSLITERATE_PROMPT,
  type PromptContext,
} from './prompt';
import {
  detectCommand,
  joinSegments,
  segmentTranscript,
  splitTrailingEnter,
  type Command,
} from './segments';

export type PipelineResult =
  | { kind: 'insert'; text: string; /** Set when cleanup failed for a reason the user can act on; the raw text was inserted. */ warning?: string; /** Rich version with bold, lists and paragraphs, when there is formatting to keep. */ html?: string; pressEnter?: boolean }
  | { kind: 'command'; command: Command };

export interface PipelineOptions {
  config: FlowConfig;
  client: CleanupClient;
  appId?: string;
  /** The focused app and its window title, used only to spell names. */
  context?: PromptContext;
  /** Per-request cleanup budget; on expiry the raw text is used. */
  timeoutMs?: number;
  /** True while the backend may be cold starting, so the first request gets a longer budget. */
  isWarming?: () => boolean;
  /** Pause before the retry. Defaults to a random 300 to 800 ms. */
  retryDelayMs?: number;
  /** Called when cleanup failed and the raw text was used instead. */
  onError?: (e: unknown) => void;
  /**
   * Text the gateway already cleaned while it transcribed, with the instruction it was given.
   * It is used only when the text and the instruction match this request exactly.
   */
  serverCleaned?: GatewayCleaned & { system: string };
  /** Called with the gateway's token counts when its cleaned text was used. */
  onGatewayUsage?: (u: { inputTokens: number; outputTokens: number }) => void;
}

const DEVANAGARI = /[ऀ-ॿ]/;

/**
 * Output is about as long as the input, so a long dictation needs longer than a short one: 4 s plus 4 ms per
 * character, capped. The model's speed varies a lot (1 to 4 s seen for a short sentence), and a timeout means
 * the raw transcript is inserted, so the limit only guards against a hung request. Translating gets 2 s more.
 */
export function cleanupTimeoutMs(text: string, translating = false): number {
  return (translating ? 6000 : 4000) + Math.min(6000, text.length * 4);
}

/** Longest first-request budget while the backend may still be cold starting. */
const WARMING_BUDGET_MS = 25_000;

/**
 * The instruction the cleanup model gets, or null when cleanup is off. Shared by the gateway-side cleanup
 * (sent with the end of the audio) and the fallback request, so both give the same result.
 */
export function cleanupSystemFor(config: FlowConfig, appId?: string, context?: PromptContext): string | null {
  const effective: FlowConfig =
    config.cleanupLevel === 'none' && config.outputLanguage ? { ...config, cleanupLevel: 'light' } : config;
  if (effective.cleanupLevel === 'none') return null;
  return buildSystemPrompt(effective, resolveTone(effective, appId), context);
}

async function cleanOne(text: string, system: string, o: PipelineOptions): Promise<string> {
  // The gateway may already have cleaned this exact text with this exact instruction while it transcribed.
  const fromGateway = o.serverCleaned;
  if (
    fromGateway &&
    typeof fromGateway.text === 'string' &&
    fromGateway.system === system &&
    fromGateway.source.trim() === text.trim()
  ) {
    try {
      const guarded = guardOutput(text, fromGateway.text);
      if (fromGateway.usage) o.onGatewayUsage?.(fromGateway.usage);
      return guarded;
    } catch {
      // The output failed the checks: fall through to a normal request.
    }
  }
  const base = o.timeoutMs ?? cleanupTimeoutMs(text, !!o.config.outputLanguage);
  const budget = () => (o.isWarming?.() ? Math.max(base, WARMING_BUDGET_MS) : base);
  // One retry for transient failures, with a fresh budget after a short pause; key and quota errors would only repeat.
  for (let attempt = 0; ; attempt++) {
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), budget());
    try {
      const out = await o.client.generate(system, buildUserMessage(text), ctl.signal);
      return guardOutput(text, out);
    } catch (e) {
      const kind = classifyError(e);
      if (
        attempt === 1 ||
        kind === 'bad-key' ||
        kind === 'quota' ||
        (e as { outcomeUnknown?: boolean })?.outcomeUnknown
      ) {
        o.onError?.(e);
        return text.trim(); // failure policy: raw transcript beats nothing
      }
    } finally {
      clearTimeout(timer);
    }
    await new Promise((r) => setTimeout(r, o.retryDelayMs ?? 300 + Math.random() * 500));
  }
}

export async function processTranscript(
  transcript: string,
  opts: PipelineOptions,
): Promise<PipelineResult> {
  // Remember the first failure the user can act on (sign in, rate limit, service down) to show it with the raw text.
  let warning: string | undefined;
  const o: PipelineOptions = {
    ...opts,
    onError: (e) => {
      if (classifyError(e) !== 'network' && classifyError(e) !== 'other') warning ??= friendlyMessage(e);
      opts.onError?.(e);
    },
  };
  transcript = stripNoiseTags(transcript);
  const command = detectCommand(transcript);
  if (command) return { kind: 'command', command };

  // A trailing "press enter" is not dictated text; Enter is pressed after the text is inserted.
  const { text: spoken, enter } = splitTrailingEnter(transcript);
  const inserted = (text: string, html?: string): PipelineResult => ({
    kind: 'insert',
    text,
    ...(html ? { html } : {}),
    ...(warning ? { warning } : {}),
    ...(enter ? { pressEnter: true } : {}),
  });

  // Translating needs the model even when cleanup is None, so that case runs at Light.
  const config: FlowConfig =
    o.config.cleanupLevel === 'none' && o.config.outputLanguage
      ? { ...o.config, cleanupLevel: 'light' }
      : o.config;
  const text =
    config.cleanupLevel === 'none' ? spoken : repairSentenceBoundary(resolveTimeBacktrack(spoken));
  const segments = segmentTranscript(text, config.snippets);
  if (config.cleanupLevel === 'none') {
    // None skips the editing model, but Hindi must still come out in Roman letters when asked.
    const wantsRoman = o.config.hindiOutput === 'hinglish';
    const romanized = await Promise.all(
      segments.map(async (s) =>
        wantsRoman && s.kind === 'text' && DEVANAGARI.test(s.text)
          ? { ...s, text: await cleanOne(s.text, TRANSLITERATE_PROMPT, o) }
          : s,
      ),
    );
    return inserted(joinSegments(romanized).trim());
  }
  const tone = resolveTone(config, o.appId);
  const system = buildSystemPrompt(config, tone, o.context);
  const cleaned = await Promise.all(
    segments.map(async (s) =>
      s.kind !== 'text' || isClearAlready(s.text, config, tone)
        ? s // snippets, and text Auto would leave unchanged, skip the model round trip
        : { ...s, text: await cleanOne(s.text, system, o) },
    ),
  );
  // The model writes lists, paragraphs and **bold** as Markdown. Apps that take only text get clean plain text;
  // apps that accept rich paste also get the formatting. Code and literal tones never ask for formatting.
  if (!config.smartFormatting || tone === 'code' || tone === 'literal') return inserted(joinSegments(cleaned));
  const plain = joinSegments(cleaned.map((s) => (s.kind === 'text' ? { ...s, text: markdownToPlain(s.text) } : s)));
  if (!cleaned.some((s) => s.kind === 'text' && hasMarkup(s.text))) return inserted(plain);
  const html = joinSegments(
    cleaned.map((s) =>
      s.kind === 'text'
        ? { ...s, text: markdownToHtml(s.text) }
        : { ...s, text: (s.kind === 'literal' ? escapeHtml(s.text) : s.text).replace(/\n/g, '<br>') },
    ),
  );
  return inserted(plain, html);
}
