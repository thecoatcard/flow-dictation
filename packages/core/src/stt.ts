/** Minimal shape of a Live server message (transcription events only). */
export interface LiveServerMessage {
  serverContent?: {
    inputTranscription?: { text?: string; finished?: boolean };
    interimInputTranscription?: { text?: string };
    turnComplete?: boolean;
    generationComplete?: boolean;
    [key: string]: unknown;
  };
  [key: string]: unknown;
}

export const STT_MIME = 'audio/pcm;rate=16000';

/** The slice of a Live session we use. Lets tests inject a fake. */
export interface LiveSessionLike {
  sendRealtimeInput(p: {
    audio?: { data: string; mimeType: string };
    audioStreamEnd?: boolean;
    /** Sent with the end of the audio: the gateway then cleans the final transcript itself. */
    cleanup?: { system: string };
  }): void;
  /** True once the gateway has said it can clean the transcript itself. */
  readonly supportsCleanup?: boolean;
  close(): void;
}

export interface LiveHandlers {
  onmessage: (m: LiveServerMessage) => void;
  onerror: (e: unknown) => void;
  onclose: (e?: unknown) => void;
}

export type LiveConnect = (h: LiveHandlers) => Promise<LiveSessionLike>;

export interface SttResult {
  text: string;
  /** Time from end-of-audio signal to result. */
  finalizeMs: number;
  /** Audio sent, for cost tracking. */
  audioSeconds: number;
  /** True when we gave up waiting for the server and used the best text so far. */
  timedOut: boolean;
  /** The gateway's cleaned version of the text, when it was asked to clean and finished in time. */
  cleaned?: GatewayCleaned;
  /** How long after the audio ended the cleaned text arrived. */
  cleanedMs?: number;
}

export interface GatewayCleaned {
  /** The transcript the gateway cleaned. The result is used only when this matches the final text. */
  source: string;
  /** The cleaned text, or null when the gateway could not produce it. */
  text: string | null;
  usage?: { inputTokens: number; outputTokens: number };
}

/** How long to wait for the gateway's cleaned text once it has said it started. Past this the caller cleans it itself. */
export const CLEANED_WAIT_MS = 3000;

export class SttError extends Error {}

/** Readable text for Error, ErrorEvent and CloseEvent alike (String() gives "[object Event]"). */
function describe(e: unknown): string {
  if (e instanceof Error) return e.message;
  if (typeof e === 'object' && e !== null) {
    const o = e as { message?: unknown; code?: unknown; reason?: unknown };
    const parts = [o.code, o.reason, o.message].filter((x) => x !== undefined && x !== '');
    if (parts.length) return parts.map(String).join(' ');
  }
  return e === undefined ? '' : String(e);
}

export interface SttOptions {
  /** Hard cap on waiting for the final transcript after audio ends. */
  finalizeTimeoutMs?: number;
  /**
   * Finish early once no new transcript text has arrived for this long after the audio ended.
   * The server sometimes never sends turnComplete; waiting out the hard cap then costs seconds.
   */
  quietMs?: number;
  /** Same, when nothing has been transcribed at all (silence), so "no speech" answers quickly. */
  emptyMs?: number;
  /** Longest wait for the gateway's cleaned text after it said it started. */
  cleanedWaitMs?: number;
}

/**
 * One push-to-talk utterance. Call pushAudio() while recording (safe before the socket is open),
 * then finish() once. Transcript = all final chunks in order + the latest interim tail.
 */
export class SttSession {
  private session: LiveSessionLike | null = null;
  private connecting: Promise<void>;
  private pending: Uint8Array[] = [];
  private finals = '';
  private interim = '';
  private error: unknown = null;
  private closed = false;
  private closeInfo = '';
  private bytes = 0;
  private lastActivity = 0;
  private done: (() => void) | null = null;
  private cleanupStarted = false;
  private cleaned: GatewayCleaned | null = null;
  /** Wakes the wait for cleaned text. Set only while waiting. */
  private wake: (() => void) | null = null;

  constructor(
    private readonly connect: LiveConnect,
    private readonly opts: SttOptions = {},
  ) {
    this.connecting = this.open();
    this.connecting.catch(() => undefined); // surfaced from finish()
  }

  private handlers(): LiveHandlers {
    return {
      onmessage: (m) => {
        const c = m.serverContent;
        if (!c) return;
        if (c.cleanupStarted) this.cleanupStarted = true;
        if (c.cleaned) {
          this.cleaned = c.cleaned as GatewayCleaned;
          this.wake?.();
        }
        if (c.inputTranscription?.text) {
          const t = c.inputTranscription.text;
          // Chunks normally append; some modes send the cumulative transcript instead.
          this.finals = this.finals && t.startsWith(this.finals) ? t : this.finals + t;
          this.interim = '';
        }
        if (c.interimInputTranscription?.text) this.interim = c.interimInputTranscription.text;
        if (c.inputTranscription?.text || c.interimInputTranscription?.text)
          this.lastActivity = Date.now();
        if (c.turnComplete || c.generationComplete) this.done?.();
      },
      onerror: (e) => {
        this.error = e;
        this.done?.();
        this.wake?.();
      },
      onclose: (e) => {
        this.closed = true;
        this.closeInfo = describe(e);
        this.done?.();
        this.wake?.();
      },
    };
  }

  /** One retry on connect failure; push-to-talk sessions are too short for anything fancier. */
  private async open(): Promise<void> {
    let lastErr: unknown;
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        this.session = await this.connect(this.handlers());
        for (const chunk of this.pending) this.send(chunk);
        this.pending = [];
        return;
      } catch (e) {
        lastErr = e;
      }
    }
    throw new SttError(`could not connect: ${describe(lastErr)}`);
  }

  private send(chunk: Uint8Array): void {
    this.session?.sendRealtimeInput({
      audio: { data: Buffer.from(chunk).toString('base64'), mimeType: STT_MIME },
    });
  }

  pushAudio(chunk: Uint8Array): void {
    this.bytes += chunk.length;
    if (this.session && !this.closed) this.send(chunk);
    else if (!this.session) this.pending.push(chunk);
  }

  /** Best text so far (finals + interim). */
  get text(): string {
    const f = this.finals;
    const i = this.interim;
    // Some modes send the interim as the whole transcript so far; appending it would say everything twice.
    if (f && i && (i.startsWith(f) || f.trimEnd().endsWith(i.trim()))) return (i.startsWith(f) ? i : f).trim();
    return (f + i).trim();
  }

  async finish(options: { cleanup?: { system: string } } = {}): Promise<SttResult> {
    const cleanup = options.cleanup;
    await this.connecting; // throws SttError if never connected
    const start = Date.now();
    let timedOut = false;
    if (!this.closed && !this.error) {
      const waited = new Promise<void>((res) => (this.done = res));
      this.session?.sendRealtimeInput({
        audioStreamEnd: true,
        ...(cleanup && this.session.supportsCleanup ? { cleanup } : {}),
      });
      const timer = new Promise<'timeout'>((res) =>
        setTimeout(() => res('timeout'), this.opts.finalizeTimeoutMs ?? 3000),
      );
      // Text has arrived and then stopped arriving: that is the final transcript, even without turnComplete.
      const quietMs = this.opts.quietMs ?? 550;
      const emptyMs = this.opts.emptyMs ?? 1500;
      let poll: ReturnType<typeof setInterval> | undefined;
      const settled = new Promise<'ok'>((res) => {
        poll = setInterval(() => {
          const idle = Date.now() - Math.max(this.lastActivity, start);
          if (idle >= (this.text ? quietMs : emptyMs)) res('ok');
        }, 40);
      });
      try {
        timedOut =
          (await Promise.race([waited.then(() => 'ok' as const), settled, timer])) === 'timeout';
      } finally {
        clearInterval(poll);
      }
    }
    // The gateway cleans the transcript while we wait here, instead of the caller sending it back in a second request.
    const waitStart = Date.now();
    if (cleanup && this.cleanupStarted && !this.cleaned && !this.closed && !this.error) {
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, this.opts.cleanedWaitMs ?? CLEANED_WAIT_MS);
        this.wake = () => {
          clearTimeout(timer);
          resolve();
        };
      });
      this.wake = null;
    }
    const result: SttResult = {
      text: this.text,
      finalizeMs: Date.now() - start,
      timedOut,
      audioSeconds: this.bytes / 32000, // 16 kHz * 2 bytes
      ...(this.cleaned ? { cleaned: this.cleaned, cleanedMs: Date.now() - waitStart } : {}),
    };
    this.session?.close();
    if (!result.text && this.error)
      throw new SttError(`transcription failed: ${describe(this.error)}`);
    if (!result.text && this.closed && this.closeInfo.trim())
      throw new SttError(`connection closed: ${this.closeInfo}`);
    return result;
  }
}
