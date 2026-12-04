import { randomUUID } from 'node:crypto';
import type { CleanupClient } from './cleanup';
import type { LiveConnect, LiveHandlers, LiveSessionLike } from './stt';

export type GatewayOperation = 'dictation_cleanup' | 'dictation_ask' | 'dictation_command' | 'dictation_speak';

export interface GatewayErrorOptions {
  status?: number;
  code?: string;
  requestId?: string;
  outcomeUnknown?: boolean;
  cause?: unknown;
}

export class GatewayError extends Error {
  readonly status?: number;
  readonly code?: string;
  readonly requestId?: string;
  readonly outcomeUnknown: boolean;

  constructor(message: string, opts: GatewayErrorOptions = {}) {
    super(message, opts.cause !== undefined ? { cause: opts.cause } : undefined);
    this.name = 'GatewayError';
    this.status = opts.status;
    this.code = opts.code;
    this.requestId = opts.requestId;
    this.outcomeUnknown =
      opts.outcomeUnknown ?? (opts.status === 409 && opts.code === 'OUTCOME_UNKNOWN');
  }
}

export interface GatewayWebSocketLike {
  binaryType: string;
  readonly readyState: number;
  send(data: string | Uint8Array | ArrayBuffer): void;
  close(code?: number, reason?: string): void;
  onopen: ((ev?: unknown) => void) | null;
  onmessage: ((ev: { data: unknown }) => void) | null;
  onerror: ((ev: unknown) => void) | null;
  onclose: ((ev: { code?: number; reason?: string }) => void) | null;
}

export interface GatewayClientConfig {
  /** Base HTTP(S) URL of AiMagicBackend, e.g. "https://api.example.com". */
  baseUrl: string;
  /** Returns the v2 installation Bearer access token. */
  getAccessToken: () => string | Promise<string>;
  /** Installation ID bound to the v2 session (required for Live `hello`). */
  installationId?: string;
  /** Optional 401 token refresh hook. Returns the fresh access token, or null if refresh failed. */
  onRefresh?: () => Promise<string | null>;
  /** Optional fetch implementation (defaults to globalThis.fetch). */
  fetch?: typeof fetch;
  /** Optional WebSocket factory (defaults to globalThis.WebSocket). */
  createWebSocket?: (url: string, protocols: string[]) => GatewayWebSocketLike;
  /** Optional Idempotency-Key generator (defaults to randomUUID). */
  newIdempotencyKey?: () => string;
}

export type GatewayAuthConfig = GatewayClientConfig;

export type GatewayPlatform = 'windows' | 'macos' | 'linux';

export interface GatewayAuthUser {
  email: string;
  role?: string;
  plan?: string;
}

export interface GatewayAuthSession {
  installationId: string;
  product: string;
  accessToken: string;
  accessExpiresIn: number;
  refreshToken: string;
  refreshExpiresAt: string;
  user: GatewayAuthUser;
}

export interface GatewayUsageBucket {
  event_count: number;
  counters: Record<string, number>;
}

export interface GatewayUsageSummary {
  from: string;
  to: string;
  observed: GatewayUsageBucket;
  estimated: GatewayUsageBucket;
  missing: { event_count: number };
}

export interface GatewayUsageEvent {
  event_id: string;
  request_id: string;
  operation: string;
  status: string;
  occurred_at: string;
  latency_ms: number;
  retries: number;
  usage: Record<string, unknown> | null;
}

export interface GatewayUsageEventsResult {
  events: GatewayUsageEvent[];
  next_cursor: string | null;
}

export interface GatewayCleanupOptions {
  /** Gateway operation ID. Defaults to 'dictation_cleanup'. */
  operation?: GatewayOperation;
  /** Logical model alias. Defaults to 'text_fast'. */
  model?: string;
  /** Sampling temperature. Defaults to 0. */
  temperature?: number;
  /** Usage callback when the gateway reports token counts. */
  onUsage?: (u: { inputTokens: number; outputTokens: number }) => void;
}

export interface GatewayStatusResult {
  status: 'available' | 'unavailable';
  policyVersion?: string;
  product?: string;
  capabilities: { http: boolean; live: boolean };
}

export interface GatewayLiveOptions {
  /** Gateway live operation ID. Defaults to 'dictation_live'. */
  operation?: string;
  /** Logical model alias. Defaults to 'live_stt'. */
  model?: string;
  /** Allowlisted tool names. Defaults to []. */
  tools?: string[];
  /** Timeout waiting for WS open + `ready` frame. Defaults to 10000 ms. */
  connectTimeoutMs?: number;
  /** Optional token refresh hook called on `auth_expiring`. Defaults to `config.getAccessToken`. */
  onReauth?: () => Promise<string | null>;
}

type LiveMessage = Parameters<LiveHandlers['onmessage']>[0];
type LiveServerContent = NonNullable<LiveMessage['serverContent']>;

function liveMessage(serverContent: LiveServerContent): LiveMessage {
  return { serverContent } as LiveMessage;
}
const WS_OPEN = 1;
const WS_CONNECTING = 0;

function normalizeBaseUrl(baseUrl: string): string {
  const trimmed = baseUrl.trim().replace(/\/+$/, '');
  let parsed: URL;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new GatewayError('Invalid gateway base URL.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new GatewayError('Gateway base URL must use http or https.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }
  // Strip any query string or hash so credentials/params can never leak into URLs.
  return `${parsed.origin}${parsed.pathname.replace(/\/+$/, '')}`;
}

function toWebSocketUrl(httpBaseUrl: string, connectPath: string): string {
  const cleanPath = connectPath.split('?')[0]!.split('#')[0]!;
  const pathWithSlash = cleanPath.startsWith('/') ? cleanPath : `/${cleanPath}`;
  const wsOrigin = httpBaseUrl.replace(/^http:/i, 'ws:').replace(/^https:/i, 'wss:');
  return `${wsOrigin}${pathWithSlash}`;
}

async function resolveAccessToken(config: GatewayClientConfig): Promise<string> {
  const token = (await config.getAccessToken()).trim();
  if (!token) {
    throw new GatewayError('Missing gateway access token.', {
      status: 401,
      code: 'UNAUTHORIZED',
    });
  }
  return token;
}

async function parseJsonSafe(res: Response): Promise<Record<string, unknown>> {
  try {
    const data: unknown = await res.json();
    return typeof data === 'object' && data !== null && !Array.isArray(data)
      ? (data as Record<string, unknown>)
      : {};
  } catch {
    return {};
  }
}

function httpErrorFromBody(status: number, body: Record<string, unknown>): GatewayError {
  const code = typeof body.code === 'string' ? body.code : undefined;
  const message =
    typeof body.error === 'string' && body.error
      ? body.error
      : typeof body.message === 'string' && body.message
        ? body.message
        : code
          ? `Gateway error ${status} (${code})`
          : `Gateway HTTP ${status}`;
  const requestId =
    typeof body.request_id === 'string'
      ? body.request_id
      : typeof body.session_id === 'string'
        ? body.session_id
        : undefined;
  return new GatewayError(message, {
    status,
    code,
    requestId,
    outcomeUnknown: status === 409 && code === 'OUTCOME_UNKNOWN',
  });
}

async function fetchWithAuthRetry(
  config: GatewayClientConfig,
  url: string,
  makeInit: (token: string) => RequestInit,
): Promise<Response> {
  const fetchFn = config.fetch ?? globalThis.fetch;
  const token = await resolveAccessToken(config);
  const send = async (accessToken: string) => {
    const init = makeInit(accessToken);
    try {
      return await fetchFn(url, init);
    } catch (cause) {
      if (init.method === 'POST') {
        throw new GatewayError('Gateway connection ended before a result was received.', {
          code: 'OUTCOME_UNKNOWN', outcomeUnknown: true, cause,
        });
      }
      throw cause;
    }
  };
  const res = await send(token);
  if (res.status === 401 && config.onRefresh) {
    const refreshed = await config.onRefresh();
    const nextToken = refreshed?.trim();
    if (nextToken) {
      return send(nextToken);
    }
  }
  return res;
}

async function getGatewayJson(config: GatewayClientConfig, url: string, signal?: AbortSignal) {
  const response = await fetchWithAuthRetry(config, url, token => ({
    method: 'GET',
    headers: { Authorization: `Bearer ${token}` },
    signal,
  }));
  const body = await parseJsonSafe(response);
  if (!response.ok) throw httpErrorFromBody(response.status, body);
  return body;
}

/** Short profile limit is 8 KiB, so stay a little under it. */
export const MAX_SHORT_SYSTEM_BYTES = 7 * 1024;

/** Cuts text to at most maxBytes of UTF-8 without splitting a character. */
export function trimToBytes(text: string, maxBytes: number): string {
  if (Buffer.byteLength(text, 'utf8') <= maxBytes) return text;
  let end = Math.min(text.length, maxBytes);
  while (end > 0 && Buffer.byteLength(text.slice(0, end), 'utf8') > maxBytes) end--;
  // Do not leave half of a surrogate pair at the end.
  const last = text.charCodeAt(end - 1);
  if (last >= 0xd800 && last <= 0xdbff) end--;
  return text.slice(0, end);
}

/** A free-tier backend sleeps when idle; this long after the last good reply it counts as cold again. */
const WARM_FOR_MS = 12 * 60_000;
/** Do not ping more often than this unless the last ping failed. */
const PING_EVERY_MS = 60_000;

export interface BackendWarmer {
  /** Fire-and-forget `GET /health`. Never throws and never waits. */
  ping(): void;
  /** True while the backend may be cold starting, so the first request should get a longer budget. */
  isWarming(): boolean;
}

export function createBackendWarmer(
  baseUrl: string,
  fetchFn: typeof fetch = globalThis.fetch,
  now: () => number = Date.now,
): BackendWarmer {
  const url = `${normalizeBaseUrl(baseUrl)}/health`;
  let lastOk = 0;
  let lastTry = 0;
  let inFlight = false;
  return {
    ping() {
      const t = now();
      if (inFlight || (lastOk && t - lastTry < PING_EVERY_MS)) return;
      inFlight = true;
      lastTry = t;
      fetchFn(url, { method: 'GET', signal: AbortSignal.timeout(60_000) })
        .then((res) => {
          if (res.ok) lastOk = now();
        })
        .catch(() => undefined)
        .finally(() => {
          inFlight = false;
        });
    },
    isWarming: () => !lastOk || now() - lastOk > WARM_FOR_MS,
  };
}

function mapCloseCodeToStatus(closeCode: unknown): number | undefined {
  switch (closeCode) {
    case 4401:
      return 401;
    case 4403:
    case 4410:
      return 403;
    case 4429:
      return 429;
    case 4503:
      return 503;
    default:
      return undefined;
  }
}

function extractUsage(
  usage: unknown,
): { inputTokens: number; outputTokens: number } | undefined {
  if (typeof usage !== 'object' || usage === null || Array.isArray(usage)) return undefined;
  const u = usage as Record<string, unknown>;
  const input =
    typeof u.input_tokens === 'number'
      ? u.input_tokens
      : typeof u.inputTokens === 'number'
        ? u.inputTokens
        : typeof u.prompt_tokens === 'number'
          ? u.prompt_tokens
          : undefined;
  const output =
    typeof u.output_tokens === 'number'
      ? u.output_tokens
      : typeof u.outputTokens === 'number'
        ? u.outputTokens
        : typeof u.completion_tokens === 'number'
          ? u.completion_tokens
          : undefined;
  if (input === undefined && output === undefined) return undefined;
  return { inputTokens: input ?? 0, outputTokens: output ?? 0 };
}

function defaultWebSocketFactory(url: string, protocols: string[]): GatewayWebSocketLike {
  const WS = globalThis.WebSocket as unknown as new (
    url: string,
    protocols?: string | string[],
  ) => GatewayWebSocketLike;
  if (typeof WS !== 'function') {
    throw new GatewayError('WebSocket is not available in this runtime.', {
      code: 'WEBSOCKET_UNAVAILABLE',
    });
  }
  return new WS(url, protocols);
}

/**
 * Creates a CleanupClient backed by AiMagicBackend's `POST /v1/ai/generate` gateway endpoint.
 */
export function createGatewayCleanupClient(
  config: GatewayClientConfig,
  options: GatewayCleanupOptions = {},
): CleanupClient {
  const baseUrl = normalizeBaseUrl(config.baseUrl);
  const newKey = config.newIdempotencyKey ?? randomUUID;
  const operation: GatewayOperation = options.operation ?? 'dictation_cleanup';
  const model = options.model ?? 'text_fast';
  const temperature = options.temperature ?? 0;

  return {
    async generate(
      system: string,
      user: string,
      signal?: AbortSignal,
      reqOptions?: { search?: boolean },
    ): Promise<string> {
      const tools =
        operation === 'dictation_ask' && reqOptions?.search ? ['google_search'] : [];
      const input: Record<string, unknown> = {
        text: user,
        temperature,
        ...(system.trim()
          ? { systemInstruction: operation === 'dictation_ask' ? system : trimToBytes(system, MAX_SHORT_SYSTEM_BYTES) }
          : {}),
      };
      const payload = JSON.stringify({ operation, model, input, tools });
      // One key per generate() call so every retry replays the same request.
      const idempotencyKey = newKey();
      const res = await fetchWithAuthRetry(config, `${baseUrl}/v1/ai/generate`, (token) => ({
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
          'Idempotency-Key': idempotencyKey,
        },
        body: payload,
        signal,
      }));
      const body = await parseJsonSafe(res);
      const stateOnly = res.ok && typeof body.state === 'string' && typeof body.text !== 'string';
      if (stateOnly || (res.status === 409 && body.code === 'OUTCOME_UNKNOWN')) {
        const requestId = typeof body.request_id === 'string' ? body.request_id : undefined;
        let state = typeof body.state === 'string' ? body.state : undefined;
        if (requestId && !signal?.aborted) {
          const timeout = AbortSignal.timeout(1500);
          const lookup = await getGatewayJson(config,
            `${baseUrl}/v1/ai/requests/${encodeURIComponent(requestId)}`,
            signal ? AbortSignal.any([signal, timeout]) : timeout,
          ).catch(() => null);
          if (lookup?.request_id === requestId && typeof lookup.state === 'string') state = lookup.state;
        }
        throw new GatewayError(`No result text available${state ? ` (${state})` : ''}.`, {
          status: res.status, code: 'OUTCOME_UNKNOWN', requestId, outcomeUnknown: true,
        });
      }
      if (!res.ok) throw httpErrorFromBody(res.status, body);
      if (typeof body.text !== 'string') throw new GatewayError('Gateway response missing text.', {
        status: res.status, code: 'INVALID_RESPONSE', outcomeUnknown: true,
      });
      const usage = extractUsage(body.usage);
      if (usage) options.onUsage?.(usage);
      return body.text;
    },
  };
}

export interface GatewaySpeakerOptions {
  /** Gateway operation ID. Defaults to 'dictation_speak'. */
  operation?: GatewayOperation;
  /** Logical model alias. Defaults to 'tts_default'. */
  model?: string;
}

/** Longest text one speak request may carry. The gateway rejects more. */
export const MAX_SPEAK_CHARS = 1200;

/**
 * Natural read-aloud voice through the gateway (`POST /v1/ai/speak`). Each call returns one WAV clip
 * for text up to MAX_SPEAK_CHARS. Callers fall back to the system voice when it throws.
 */
export function createGatewaySpeaker(config: GatewayClientConfig, options: GatewaySpeakerOptions = {}) {
  const baseUrl = normalizeBaseUrl(config.baseUrl);
  const newKey = config.newIdempotencyKey ?? randomUUID;
  const operation: GatewayOperation = options.operation ?? 'dictation_speak';
  const model = options.model ?? 'tts_default';

  return {
    async synthesize(text: string, signal?: AbortSignal): Promise<Buffer> {
      const payload = JSON.stringify({ operation, model, input: { text } });
      const idempotencyKey = newKey();
      const res = await fetchWithAuthRetry(config, `${baseUrl}/v1/ai/speak`, (token) => ({
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
          'Idempotency-Key': idempotencyKey,
        },
        body: payload,
        signal,
      }));
      const body = await parseJsonSafe(res);
      if (!res.ok) throw httpErrorFromBody(res.status, body);
      if (typeof body.audio !== 'string' || body.audio.length === 0) {
        throw new GatewayError('Gateway response is missing audio.', { status: res.status, code: 'INVALID_RESPONSE' });
      }
      return Buffer.from(body.audio, 'base64');
    },
  };
}

/**
 * Checks gateway availability and product capabilities via `GET /v1/ai/status`.
 */
export async function checkGatewayStatus(
  config: GatewayClientConfig,
  signal?: AbortSignal,
): Promise<GatewayStatusResult> {
  const baseUrl = normalizeBaseUrl(config.baseUrl);
  const body = await getGatewayJson(config, `${baseUrl}/v1/ai/status`, signal);
  const caps = body.capabilities as Record<string, unknown> | undefined;
  const discovery = body.status === 'available'
    ? await getGatewayJson(config, `${baseUrl}/v1/ai/models`, signal)
    : {};
  const operations = Array.isArray(discovery.operations) ? discovery.operations : [];
  const supports = (operation: string, model: string) => operations.some(entry =>
    entry?.operation === operation && entry.enabled === true && Array.isArray(entry.models) && entry.models.includes(model),
  );
  const http = caps?.http === true && supports('dictation_cleanup', 'text_fast');
  const live = caps?.live === true && supports('dictation_live', 'live_stt');
  return {
    status: http || live ? 'available' : 'unavailable',
    ...(typeof body.policy_version === 'string' ? { policyVersion: body.policy_version } : {}),
    ...(typeof body.product === 'string' ? { product: body.product } : {}),
    capabilities: {
      http,
      live,
    },
  };
}

/**
 * Creates a LiveConnect backed by AiMagicBackend's `aimagic-live.v1` gateway protocol:
 * 1. `POST /v1/ai/live/sessions` -> `{ session_id, ticket, connect_path, subprotocol }`
 * 2. WebSocket to `<wsBaseUrl><connect_path>` with subprotocols `[subprotocol, "ticket.<ticket>"]`
 * 3. `hello` -> `ready` -> binary PCM 16-bit mono 16kHz frames -> `audio_end` -> `transcript` / `turn_complete` -> `close`
 */
export function createGatewayLiveConnect(
  config: GatewayClientConfig,
  options: GatewayLiveOptions = {},
): LiveConnect {
  const baseUrl = normalizeBaseUrl(config.baseUrl);
  const createWs = config.createWebSocket ?? defaultWebSocketFactory;
  const newKey = config.newIdempotencyKey ?? randomUUID;
  const operation = options.operation ?? 'dictation_live';
  const model = options.model ?? 'live_stt';
  const tools = options.tools ?? [];
  const connectTimeoutMs = options.connectTimeoutMs ?? 10_000;

  return async (handlers: LiveHandlers): Promise<LiveSessionLike> => {
    const installationId = config.installationId?.trim();
    if (!installationId) {
      throw new GatewayError('Missing installationId for gateway live session.', {
        status: 400,
        code: 'INVALID_REQUEST',
      });
    }
    const payload = JSON.stringify({ operation, model, tools });
    const idempotencyKey = newKey();
    const sessionRes = await fetchWithAuthRetry(
      config,
      `${baseUrl}/v1/ai/live/sessions`,
      (token) => ({
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${token}`,
          'Idempotency-Key': idempotencyKey,
        },
        body: payload,
        signal: AbortSignal.timeout(8000),
      }),
    );
    const sessionBody = await parseJsonSafe(sessionRes);
    if (!sessionRes.ok) throw httpErrorFromBody(sessionRes.status, sessionBody);

    const sessionId =
      typeof sessionBody.session_id === 'string' ? sessionBody.session_id : '';
    const ticket = typeof sessionBody.ticket === 'string' ? sessionBody.ticket : '';
    const connectPath =
      typeof sessionBody.connect_path === 'string' && sessionBody.connect_path
        ? sessionBody.connect_path
        : '/v1/ai/live/connect';
    const subprotocol =
      typeof sessionBody.subprotocol === 'string' && sessionBody.subprotocol
        ? sessionBody.subprotocol
        : 'aimagic-live.v1';

    if (!sessionId || !ticket) {
      throw new GatewayError('Gateway live session response missing session_id or ticket.', {
        status: sessionRes.status,
        code: 'INVALID_RESPONSE',
      });
    }

    const deleteLiveSession = () => {
      void fetchWithAuthRetry(
        config,
        `${baseUrl}/v1/ai/live/sessions/${encodeURIComponent(sessionId)}`,
        (token) => ({
          method: 'DELETE',
          headers: { Authorization: `Bearer ${token}` },
          signal: AbortSignal.timeout(8000),
        }),
      ).catch(() => undefined);
    };

    const wsUrl = toWebSocketUrl(baseUrl, connectPath);
    let ws: GatewayWebSocketLike;
    try {
      ws = createWs(wsUrl, [subprotocol, `ticket.${ticket}`]);
      ws.binaryType = 'arraybuffer';
    } catch (error) {
      deleteLiveSession();
      throw error;
    }

    let closedByClient = false;

    // Set when the gateway says in `ready` that it can clean the final transcript itself.
    let cleanupSupported = false;
    const adapter: LiveSessionLike = {
      get supportsCleanup() {
        return cleanupSupported;
      },
      sendRealtimeInput(p) {
        if (ws.readyState !== WS_OPEN) return;
        if (p.audio?.data) {
          const pcm = Buffer.from(p.audio.data, 'base64');
          ws.send(new Uint8Array(pcm.buffer, pcm.byteOffset, pcm.byteLength));
        }
        if (p.audioStreamEnd) {
          const system = cleanupSupported ? p.cleanup?.system : undefined;
          ws.send(JSON.stringify({ type: 'audio_end', ...(system ? { cleanup: { system } } : {}) }));
        }
      },
      close() {
        if (closedByClient) return;
        closedByClient = true;
        deleteLiveSession();
        try {
          if (ws.readyState === WS_OPEN) {
            ws.send(JSON.stringify({ type: 'close' }));
            ws.close(1000);
          } else if (ws.readyState === WS_CONNECTING) {
            ws.close(1000);
          }
        } catch {
          // Socket may already be closing or closed.
        }
      },
    };

    return new Promise<LiveSessionLike>((resolve, reject) => {
      let settled = false;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        adapter.close();
        reject(
          new GatewayError('Timed out waiting for gateway live session ready.', {
            code: 'CONNECT_TIMEOUT',
          }),
        );
      }, connectTimeoutMs);

      const finishResolve = () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        resolve(adapter);
      };

      const finishReject = (err: unknown) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        adapter.close();
        reject(err);
      };

      ws.onopen = () => {
        try {
          ws.send(
            JSON.stringify({
              type: 'hello',
              session_id: sessionId,
              installation_id: installationId,
            }),
          );
        } catch (err) {
          finishReject(err);
        }
      };

      ws.onmessage = (ev) => {
        if (typeof ev.data !== 'string') return; // binary model audio frames are ignored for STT
        let frame: Record<string, unknown>;
        try {
          const parsed: unknown = JSON.parse(ev.data);
          if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return;
          frame = parsed as Record<string, unknown>;
        } catch {
          return;
        }

        switch (frame.type) {
          case 'ready':
            cleanupSupported = Array.isArray(frame.features) && frame.features.includes('cleanup');
            finishResolve();
            return;
          case 'cleanup_started':
            handlers.onmessage(liveMessage({ cleanupStarted: true }));
            return;
          case 'cleaned': {
            if (typeof frame.source !== 'string') return;
            const usage = extractUsage(frame.usage);
            handlers.onmessage(
              liveMessage({
                cleaned: {
                  source: frame.source,
                  text: typeof frame.text === 'string' ? frame.text : null,
                  ...(usage ? { usage } : {}),
                },
              }),
            );
            return;
          }
          case 'transcript': {
            if (frame.role !== 'input' || typeof frame.text !== 'string') return;
            if (frame.final) {
              handlers.onmessage(liveMessage({ inputTranscription: { text: frame.text } }));
            } else {
              handlers.onmessage(
                liveMessage({ interimInputTranscription: { text: frame.text } }),
              );
            }
            return;
          }
          case 'text': {
            if (typeof frame.text === 'string') {
              handlers.onmessage(
                liveMessage({ modelTurn: { parts: [{ text: frame.text }] } }),
              );
            }
            return;
          }
          case 'turn_complete':
            handlers.onmessage(liveMessage({ turnComplete: true }));
            return;
          case 'auth_expiring': {
            const refresh =
              options.onReauth ??
              config.onRefresh ??
              (() => Promise.resolve(config.getAccessToken()));
            void Promise.resolve(refresh())
              .then((fresh) => {
                if (fresh && ws.readyState === WS_OPEN) {
                  ws.send(JSON.stringify({ type: 'reauth', access_token: fresh.trim() }));
                }
              })
              .catch(() => undefined);
            return;
          }
          case 'closing': {
            const code = typeof frame.code === 'string' ? frame.code : 'CLOSING';
            const message =
              typeof frame.message === 'string' && frame.message ? frame.message : code;
            const err = new GatewayError(message, {
              code,
              status: mapCloseCodeToStatus(frame.close_code),
              requestId: sessionId,
            });
            if (!settled) finishReject(err);
            else handlers.onerror(err);
            return;
          }
          default:
            return;
        }
      };

      ws.onerror = (ev) => {
        if (!settled) {
          finishReject(
            ev instanceof Error
              ? ev
              : new GatewayError('Gateway live WebSocket error.', {
                  code: 'WEBSOCKET_ERROR',
                  cause: ev,
                }),
          );
        } else {
          handlers.onerror(ev);
        }
      };

      ws.onclose = (ev) => {
        if (!settled) {
          finishReject(
            new GatewayError(
              `Gateway live socket closed before ready (${ev?.code ?? 'unknown'}).`,
              {
                code: 'SOCKET_CLOSED',
                status: mapCloseCodeToStatus(ev?.code),
              },
            ),
          );
        } else {
          handlers.onclose(ev);
        }
      };
    });
  };
}

function parseAuthUser(raw: unknown, fallbackEmail = ''): GatewayAuthUser {
  const u =
    typeof raw === 'object' && raw !== null && !Array.isArray(raw)
      ? (raw as Record<string, unknown>)
      : {};
  const email =
    typeof u.email === 'string' && u.email.trim() ? u.email.trim() : fallbackEmail.trim();
  const role = typeof u.role === 'string' && u.role.trim() ? u.role.trim() : undefined;
  const plan = typeof u.plan === 'string' && u.plan.trim() ? u.plan.trim() : undefined;
  return {
    email,
    ...(role ? { role } : {}),
    ...(plan ? { plan } : {}),
  };
}

function parseAuthSession(
  body: Record<string, unknown>,
  status: number,
  fallbackUser?: GatewayAuthUser,
): GatewayAuthSession {
  const installationId =
    typeof body.installation_id === 'string' ? body.installation_id.trim() : '';
  const product = typeof body.product === 'string' && body.product.trim() ? body.product.trim() : 'dictation';
  const accessToken = typeof body.access_token === 'string' ? body.access_token.trim() : '';
  const refreshToken = typeof body.refresh_token === 'string' ? body.refresh_token.trim() : '';
  const accessExpiresIn =
    typeof body.access_expires_in === 'number' && Number.isFinite(body.access_expires_in)
      ? body.access_expires_in
      : 0;
  const refreshExpiresAt =
    typeof body.refresh_expires_at === 'string' ? body.refresh_expires_at : '';

  if (!installationId || !accessToken || !refreshToken) {
    throw new GatewayError('Gateway auth session response missing required session fields.', {
      status,
      code: 'INVALID_RESPONSE',
    });
  }

  const parsedUser = parseAuthUser(body.user, fallbackUser?.email ?? '');
  const user: GatewayAuthUser = {
    email: parsedUser.email || fallbackUser?.email || '',
    ...(parsedUser.role ?? fallbackUser?.role ? { role: parsedUser.role ?? fallbackUser?.role } : {}),
    ...(parsedUser.plan ?? fallbackUser?.plan ? { plan: parsedUser.plan ?? fallbackUser?.plan } : {}),
  };

  return {
    installationId,
    product,
    accessToken,
    accessExpiresIn,
    refreshToken,
    refreshExpiresAt,
    user,
  };
}

function parseUsageBucket(raw: unknown): GatewayUsageBucket {
  const obj =
    typeof raw === 'object' && raw !== null && !Array.isArray(raw)
      ? (raw as Record<string, unknown>)
      : {};
  const eventCount =
    typeof obj.event_count === 'number' && Number.isFinite(obj.event_count) ? obj.event_count : 0;
  const counters: Record<string, number> = {};
  if (typeof obj.counters === 'object' && obj.counters !== null && !Array.isArray(obj.counters)) {
    for (const [k, v] of Object.entries(obj.counters as Record<string, unknown>)) {
      if (typeof v === 'number' && Number.isFinite(v)) counters[k] = v;
    }
  }
  return { event_count: eventCount, counters };
}

/**
 * Requests a login OTP email via `POST /auth/login`.
 */
export async function requestGatewayOtp(
  baseUrl: string,
  email: string,
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<{ message: string }> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const cleanEmail = email.trim();
  if (!cleanEmail) {
    throw new GatewayError('Email address is required.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }
  const res = await fetchFn(`${cleanUrl}/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email: cleanEmail }),
  });
  const body = await parseJsonSafe(res);
  if (!res.ok) throw httpErrorFromBody(res.status, body);
  return {
    message: typeof body.message === 'string' && body.message ? body.message : 'OTP sent.',
  };
}

/**
 * Verifies an OTP via `POST /auth/verify` and registers a native installation session via
 * `POST /auth/v2/installations/session`.
 */
export async function verifyOtpAndCreateSession(
  baseUrl: string,
  params: {
    email: string;
    otp: string;
    product?: string;
    platform: GatewayPlatform;
    version: string;
    /** Optional invite code. Only used when this verify creates the account. */
    referralCode?: string;
  },
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<GatewayAuthSession> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const email = params.email.trim();
  const otp = params.otp.trim();
  const product = (params.product ?? 'dictation').trim() || 'dictation';
  const version = params.version.trim();
  const referralCode = params.referralCode?.trim() || undefined;

  if (!email || !otp) {
    throw new GatewayError('Email and OTP are required.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }

  const verifyRes = await fetchFn(`${cleanUrl}/auth/verify`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    // Own session slot per app: signing in here never logs the user out of other AiMagic apps.
    body: JSON.stringify({ email, otp, client: 'dictation', ...(referralCode ? { referralCode } : {}) }),
  });
  const verifyBody = await parseJsonSafe(verifyRes);
  if (!verifyRes.ok) throw httpErrorFromBody(verifyRes.status, verifyBody);

  const legacyToken = typeof verifyBody.token === 'string' ? verifyBody.token.trim() : '';
  if (!legacyToken) {
    throw new GatewayError('OTP verification response missing token.', {
      status: verifyRes.status,
      code: 'INVALID_RESPONSE',
    });
  }
  const verifyUser = parseAuthUser(verifyBody.user, email);

  const sessionRes = await fetchFn(`${cleanUrl}/auth/v2/installations/session`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${legacyToken}`,
    },
    body: JSON.stringify({
      product,
      platform: params.platform,
      version,
    }),
  });
  const sessionBody = await parseJsonSafe(sessionRes);
  if (!sessionRes.ok) throw httpErrorFromBody(sessionRes.status, sessionBody);

  return parseAuthSession(sessionBody, sessionRes.status, verifyUser);
}

/**
 * Rotates an installation session via `POST /auth/v2/installations/refresh`.
 */
export async function refreshGatewaySession(
  baseUrl: string,
  params: { refreshToken: string; installationId: string },
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<GatewayAuthSession> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const refreshToken = params.refreshToken.trim();
  const installationId = params.installationId.trim();
  if (!refreshToken || !installationId) {
    throw new GatewayError('Refresh token and installation ID are required.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }

  const res = await fetchFn(`${cleanUrl}/auth/v2/installations/refresh`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      refresh_token: refreshToken,
      installation_id: installationId,
    }),
  });
  const body = await parseJsonSafe(res);
  if (!res.ok) throw httpErrorFromBody(res.status, body);
  return parseAuthSession(body, res.status);
}

/**
 * Revokes an installation session via `POST /auth/v2/installations/logout`.
 */
export async function logoutGatewaySession(
  baseUrl: string,
  params: { refreshToken: string; installationId: string },
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<void> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const refreshToken = params.refreshToken.trim();
  const installationId = params.installationId.trim();
  if (!refreshToken || !installationId) {
    throw new GatewayError('Refresh token and installation ID are required.', {
      status: 400,
      code: 'INVALID_REQUEST',
    });
  }

  const res = await fetchFn(`${cleanUrl}/auth/v2/installations/logout`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      refresh_token: refreshToken,
      installation_id: installationId,
    }),
  });
  const body = await parseJsonSafe(res);
  if (!res.ok) throw httpErrorFromBody(res.status, body);
}

/**
 * Fetches server-tracked usage summary via `GET /v1/ai/usage`.
 */
export async function fetchGatewayUsage(
  baseUrl: string,
  accessToken: string,
  params: { from?: string; to?: string } = {},
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<GatewayUsageSummary> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const token = accessToken.trim();
  if (!token) {
    throw new GatewayError('Missing gateway access token.', {
      status: 401,
      code: 'UNAUTHORIZED',
    });
  }

  const url = new URL(`${cleanUrl}/v1/ai/usage`);
  if (params.from) url.searchParams.set('from', params.from);
  if (params.to) url.searchParams.set('to', params.to);

  const res = await fetchFn(url.toString(), {
    method: 'GET',
    headers: { Authorization: `Bearer ${token}` },
  });
  const body = await parseJsonSafe(res);
  if (!res.ok) throw httpErrorFromBody(res.status, body);

  const missingObj =
    typeof body.missing === 'object' && body.missing !== null && !Array.isArray(body.missing)
      ? (body.missing as Record<string, unknown>)
      : {};

  return {
    from: typeof body.from === 'string' ? body.from : (params.from ?? ''),
    to: typeof body.to === 'string' ? body.to : (params.to ?? ''),
    observed: parseUsageBucket(body.observed),
    estimated: parseUsageBucket(body.estimated),
    missing: {
      event_count:
        typeof missingObj.event_count === 'number' && Number.isFinite(missingObj.event_count)
          ? missingObj.event_count
          : 0,
    },
  };
}

/**
 * Fetches server-tracked usage events via `GET /v1/ai/usage/events`.
 */
export async function fetchGatewayUsageEvents(
  baseUrl: string,
  accessToken: string,
  params: { limit?: number; cursor?: string } = {},
  fetchFn: typeof fetch = globalThis.fetch,
): Promise<GatewayUsageEventsResult> {
  const cleanUrl = normalizeBaseUrl(baseUrl);
  const token = accessToken.trim();
  if (!token) {
    throw new GatewayError('Missing gateway access token.', {
      status: 401,
      code: 'UNAUTHORIZED',
    });
  }

  const url = new URL(`${cleanUrl}/v1/ai/usage/events`);
  const limit = params.limit ?? 20;
  url.searchParams.set('limit', String(limit));
  if (params.cursor) url.searchParams.set('cursor', params.cursor);

  const res = await fetchFn(url.toString(), {
    method: 'GET',
    headers: { Authorization: `Bearer ${token}` },
  });
  const body = await parseJsonSafe(res);
  if (!res.ok) throw httpErrorFromBody(res.status, body);

  const rawEvents = Array.isArray(body.events) ? body.events : [];
  const events: GatewayUsageEvent[] = rawEvents
    .filter((item): item is Record<string, unknown> => typeof item === 'object' && item !== null)
    .map((e) => ({
      event_id: typeof e.event_id === 'string' ? e.event_id : '',
      request_id: typeof e.request_id === 'string' ? e.request_id : '',
      operation: typeof e.operation === 'string' ? e.operation : '',
      status: typeof e.status === 'string' ? e.status : '',
      occurred_at: typeof e.occurred_at === 'string' ? e.occurred_at : '',
      latency_ms: typeof e.latency_ms === 'number' && Number.isFinite(e.latency_ms) ? e.latency_ms : 0,
      retries: typeof e.retries === 'number' && Number.isFinite(e.retries) ? e.retries : 0,
      usage:
        typeof e.usage === 'object' && e.usage !== null && !Array.isArray(e.usage)
          ? (e.usage as Record<string, unknown>)
          : null,
    }));

  return {
    events,
    next_cursor: typeof body.next_cursor === 'string' ? body.next_cursor : null,
  };
}
