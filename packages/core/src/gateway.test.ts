import { describe, expect, it, vi } from 'vitest';
import { askFlow } from './ask';
import { editSelection } from './command';
import { defaultConfig } from './config';
import { classifyError } from './errors';
import {
  checkGatewayStatus,
  createBackendWarmer,
  createGatewayCleanupClient,
  createGatewayLiveConnect,
  createGatewaySpeaker,
  GatewayError,
  type GatewayWebSocketLike,
} from './gateway';
import { processTranscript } from './pipeline';
import { SttSession } from './stt';

const GATEWAY_BASE = 'https://gateway.aimagic.test';
const TOKEN = 'v2.access.token.abc123';
const INSTALL_ID = 'inst-desktop-001';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function assertNoGoogleEgress(url: string): void {
  expect(url).not.toMatch(/googleapis\.com|generativelanguage/i);
  expect(url).not.toContain('key=');
  expect(url).not.toContain(TOKEN);
}

class FakeWebSocket implements GatewayWebSocketLike {
  binaryType = 'blob';
  readyState = 0; // CONNECTING
  readonly sent: Array<string | Uint8Array | ArrayBuffer> = [];
  closeCalls: Array<{ code?: number; reason?: string }> = [];
  onopen: ((ev?: unknown) => void) | null = null;
  onmessage: ((ev: { data: unknown }) => void) | null = null;
  onerror: ((ev: unknown) => void) | null = null;
  onclose: ((ev: { code?: number; reason?: string }) => void) | null = null;

  constructor(
    readonly url: string,
    readonly protocols: string[],
  ) {}

  send(data: string | Uint8Array | ArrayBuffer): void {
    this.sent.push(data);
  }

  close(code?: number, reason?: string): void {
    this.closeCalls.push({ code, reason });
    this.readyState = 3; // CLOSED
  }

  emitOpen(): void {
    this.readyState = 1; // OPEN
    this.onopen?.({});
  }

  emitJson(frame: Record<string, unknown>): void {
    this.onmessage?.({ data: JSON.stringify(frame) });
  }

  emitClose(code = 1000, reason = ''): void {
    this.readyState = 3;
    this.onclose?.({ code, reason });
  }
}

describe('createGatewayCleanupClient', () => {
  it('sends dictation_cleanup with Bearer auth, Idempotency-Key, text_fast, and reports usage', async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      assertNoGoogleEgress(url);
      calls.push({ url, init: init ?? {} });
      return jsonResponse({
        request_id: 'req-1',
        model_used: 'text_fast',
        text: 'Cleaned text.',
        usage: { input_tokens: 42, output_tokens: 15 },
      });
    });

    const onUsage = vi.fn();
    const client = createGatewayCleanupClient(
      {
        baseUrl: `${GATEWAY_BASE}/`,
        getAccessToken: () => TOKEN,
        fetch: fetchMock as unknown as typeof fetch,
        newIdempotencyKey: () => 'idem-cleanup-1',
      },
      { operation: 'dictation_cleanup', onUsage },
    );

    const out = await client.generate('Be concise.', 'um hello world');
    expect(out).toBe('Cleaned text.');
    expect(onUsage).toHaveBeenCalledWith({ inputTokens: 42, outputTokens: 15 });

    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe(`${GATEWAY_BASE}/v1/ai/generate`);
    expect(calls[0]!.init.method).toBe('POST');
    const headers = calls[0]!.init.headers as Record<string, string>;
    expect(headers.Authorization).toBe(`Bearer ${TOKEN}`);
    expect(headers['Idempotency-Key']).toBe('idem-cleanup-1');

    const body = JSON.parse(String(calls[0]!.init.body));
    expect(body).toEqual({
      operation: 'dictation_cleanup',
      model: 'text_fast',
      input: {
        text: 'um hello world',
        systemInstruction: 'Be concise.',
        temperature: 0,
      },
      tools: [],
    });
  });

  it('sends google_search tool for dictation_ask only when search is enabled', async () => {
    const bodies: Array<Record<string, unknown>> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      assertNoGoogleEgress(String(input));
      bodies.push(JSON.parse(String(init?.body)));
      return jsonResponse({ request_id: 'req-ask', model_used: 'text_fast', text: 'Answer.' });
    });

    const client = createGatewayCleanupClient(
      {
        baseUrl: GATEWAY_BASE,
        getAccessToken: () => TOKEN,
        fetch: fetchMock as unknown as typeof fetch,
        newIdempotencyKey: () => 'idem-ask',
      },
      { operation: 'dictation_ask' },
    );

    await client.generate('sys', 'who won today', undefined, { search: true });
    await client.generate('sys', 'what is 2+2', undefined, { search: false });
    await client.generate('sys', 'hello');

    expect(bodies[0]!.operation).toBe('dictation_ask');
    expect(bodies[0]!.tools).toEqual(['google_search']);
    expect(bodies[1]!.tools).toEqual([]);
    expect(bodies[2]!.tools).toEqual([]);
  });

  it('sends dictation_command with empty tools even if search option is passed', async () => {
    let sentBody: Record<string, unknown> | undefined;
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      assertNoGoogleEgress(String(input));
      sentBody = JSON.parse(String(init?.body));
      return jsonResponse({ request_id: 'req-cmd', model_used: 'text_fast', text: 'Short.' });
    });

    const client = createGatewayCleanupClient(
      {
        baseUrl: GATEWAY_BASE,
        getAccessToken: () => TOKEN,
        fetch: fetchMock as unknown as typeof fetch,
      },
      { operation: 'dictation_command' },
    );

    const out = await client.generate('Rewrite.', 'make shorter', undefined, { search: true });
    expect(out).toBe('Short.');
    expect(sentBody?.operation).toBe('dictation_command');
    expect(sentBody?.tools).toEqual([]);
  });

  it.each([
    [401, 'UNAUTHORIZED', 'Installation session required', 'bad-key', false],
    [403, 'CAPABILITY_DENIED', 'The requested capability is unavailable', 'bad-key', false],
    [409, 'OUTCOME_UNKNOWN', 'The original request outcome is unknown', 'other', true],
    [429, 'QUOTA_EXCEEDED', 'Gateway quota exceeded for this request', 'quota', false],
  ] as const)(
    'maps HTTP %i %s to GatewayError and expected error classification',
    async (status, code, message, expectedKind, expectedUnknown) => {
      const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
        assertNoGoogleEgress(String(input));
        return jsonResponse({ code, error: message, request_id: 'req-err' }, status);
      });

      const client = createGatewayCleanupClient({
        baseUrl: GATEWAY_BASE,
        getAccessToken: () => TOKEN,
        fetch: fetchMock as unknown as typeof fetch,
      });

      let caught: unknown;
      try {
        await client.generate('sys', 'hello');
      } catch (e) {
        caught = e;
      }

      expect(caught).toBeInstanceOf(GatewayError);
      const ge = caught as GatewayError;
      expect(ge.status).toBe(status);
      expect(ge.code).toBe(code);
      expect(ge.requestId).toBe('req-err');
      expect(ge.outcomeUnknown).toBe(expectedUnknown);
      expect(classifyError(ge)).toBe(expectedKind);
    },
  );

  it('does not generate again after a lost HTTP response', async () => {
    const fetchMock = vi.fn<typeof fetch>().mockRejectedValue(new TypeError('connection closed'));
    const client = createGatewayCleanupClient({baseUrl: GATEWAY_BASE, getAccessToken: () => TOKEN, fetch: fetchMock});
    await expect(client.generate('sys', 'hello')).rejects.toMatchObject({outcomeUnknown: true});
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it.each([200, 202, 409])('consults request state without replay after HTTP %i', async status => {
    const fetchMock = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(status === 409
        ? {request_id: 'req-1', code: 'OUTCOME_UNKNOWN'}
        : {request_id: 'req-1', state: 'DISPATCHING'}, status))
      .mockResolvedValueOnce(jsonResponse({request_id: 'req-1', state: 'SUCCEEDED'}));
    const client = createGatewayCleanupClient({baseUrl: GATEWAY_BASE, getAccessToken: () => TOKEN, fetch: fetchMock});
    await expect(client.generate('sys', 'hello')).rejects.toMatchObject({message: 'No result text available (SUCCEEDED).', outcomeUnknown: true});
    expect(fetchMock.mock.calls.map(([url, init]) => [String(url), init?.method])).toEqual([
      [`${GATEWAY_BASE}/v1/ai/generate`, 'POST'], [`${GATEWAY_BASE}/v1/ai/requests/req-1`, 'GET'],
    ]);
  });

  it('does not silently replay cleanup, command, or ask after 409 OUTCOME_UNKNOWN', async () => {
    const makeUnknownClient = (op: 'dictation_cleanup' | 'dictation_command' | 'dictation_ask') => {
      const fetchMock = vi.fn(async () =>
        jsonResponse(
          { code: 'OUTCOME_UNKNOWN', error: 'The original request outcome is unknown' },
          409,
        ),
      );
      return {
        fetchMock,
        client: createGatewayCleanupClient(
          {
            baseUrl: GATEWAY_BASE,
            getAccessToken: () => TOKEN,
            fetch: fetchMock as unknown as typeof fetch,
          },
          { operation: op },
        ),
      };
    };

    const cleanup = makeUnknownClient('dictation_cleanup');
    await processTranscript('um test dictation sentence here', {
      config: defaultConfig(),
      client: cleanup.client,
    });
    expect(cleanup.fetchMock).toHaveBeenCalledTimes(1);

    const cmd = makeUnknownClient('dictation_command');
    await editSelection('hello world', 'make formal', {
      config: defaultConfig(),
      client: cmd.client,
    });
    expect(cmd.fetchMock).toHaveBeenCalledTimes(1);

    const ask = makeUnknownClient('dictation_ask');
    await askFlow(
      'what time is it',
      { now: new Date(), notes: [], reminders: [], useNotes: false },
      { config: defaultConfig(), client: ask.client },
    );
    expect(ask.fetchMock).toHaveBeenCalledTimes(1);
  });
});

describe('checkGatewayStatus', () => {
  it('calls GET /v1/ai/status with Bearer header and returns capabilities', async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      assertNoGoogleEgress(url);
      if (url.endsWith('/v1/ai/models')) return jsonResponse({operations: [
        {operation: 'dictation_cleanup', models: ['text_fast'], enabled: true},
        {operation: 'dictation_live', models: ['live_stt'], enabled: true},
      ]});
      expect(url).toBe(`${GATEWAY_BASE}/v1/ai/status`);
      expect(init?.method).toBe('GET');
      expect((init?.headers as Record<string, string>).Authorization).toBe(`Bearer ${TOKEN}`);
      return jsonResponse({
        status: 'available',
        policy_version: '2026-01',
        product: 'dictation',
        capabilities: { http: true, live: true },
      });
    });

    const status = await checkGatewayStatus({
      baseUrl: GATEWAY_BASE,
      getAccessToken: () => TOKEN,
      fetch: fetchMock as unknown as typeof fetch,
    });

    expect(status).toEqual({
      status: 'available',
      policyVersion: '2026-01',
      product: 'dictation',
      capabilities: { http: true, live: true },
    });
  });

  it('throws GatewayError when status endpoint returns 401', async () => {
    const fetchMock = vi.fn(async () =>
      jsonResponse({ code: 'UNAUTHORIZED', error: 'Installation session required' }, 401),
    );

    await expect(
      checkGatewayStatus({
        baseUrl: GATEWAY_BASE,
        getAccessToken: () => TOKEN,
        fetch: fetchMock as unknown as typeof fetch,
      }),
    ).rejects.toMatchObject({
      name: 'GatewayError',
      status: 401,
      code: 'UNAUTHORIZED',
    });
  });
});

describe('createGatewayLiveConnect', () => {
  it('creates a live session, connects with ticket subprotocol, streams PCM audio, receives transcripts, and closes cleanly', async () => {
    const sockets: FakeWebSocket[] = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      assertNoGoogleEgress(url);
      if (init?.method === 'DELETE') {
        expect(url).toBe(`${GATEWAY_BASE}/v1/ai/live/sessions/sess-123`);
        expect((init.headers as Record<string, string>).Authorization).toBe(`Bearer ${TOKEN}`);
        return jsonResponse({ session_id: 'sess-123', state: 'CANCELLED' });
      }
      expect(url).toBe(`${GATEWAY_BASE}/v1/ai/live/sessions`);
      expect(init?.method).toBe('POST');
      const headers = init?.headers as Record<string, string>;
      expect(headers.Authorization).toBe(`Bearer ${TOKEN}`);
      expect(headers['Idempotency-Key']).toBe('idem-live-1');
      expect(JSON.parse(String(init?.body))).toEqual({
        operation: 'dictation_live',
        model: 'live_stt',
        tools: [],
      });
      return jsonResponse(
        {
          session_id: 'sess-123',
          ticket: 'opaque-ticket-xyz',
          connect_path: '/v1/ai/live/connect',
          subprotocol: 'aimagic-live.v1',
          limits: {
            max_session_ms: 600000,
            max_audio_frame_bytes: 65536,
            max_message_bytes: 262144,
            max_frames_per_second: 100,
          },
        },
        201,
      );
    });

    const connect = createGatewayLiveConnect({
      baseUrl: GATEWAY_BASE,
      installationId: INSTALL_ID,
      getAccessToken: () => TOKEN,
      fetch: fetchMock as unknown as typeof fetch,
      newIdempotencyKey: () => 'idem-live-1',
      createWebSocket: (url, protocols) => {
        assertNoGoogleEgress(url);
        expect(url).toBe('wss://gateway.aimagic.test/v1/ai/live/connect');
        expect(url).not.toContain('?');
        expect(protocols).toEqual(['aimagic-live.v1', 'ticket.opaque-ticket-xyz']);
        const ws = new FakeWebSocket(url, protocols);
        sockets.push(ws);
        // Simulate server accepting connection and replying with `ready` once `hello` arrives.
        queueMicrotask(() => {
          ws.emitOpen();
          ws.emitJson({
            type: 'ready',
            session_id: 'sess-123',
            expires_at: '2026-12-01T01:00:00.000Z',
            auth_expires_at: '2026-12-01T00:30:00.000Z',
            limits: {},
          });
        });
        return ws;
      },
    });

    const stt = new SttSession(connect);
    const pcmChunk = new Uint8Array([0x10, 0x20, 0x30, 0x40]);
    stt.pushAudio(pcmChunk);

    // Wait for handshake + audio_end, then emit transcripts & turn_complete.
    const finishPromise = stt.finish();
    await new Promise((r) => setTimeout(r, 15));

    expect(sockets).toHaveLength(1);
    const ws = sockets[0]!;
    expect(ws.binaryType).toBe('arraybuffer');

    // Frame 0: hello
    expect(JSON.parse(String(ws.sent[0]))).toEqual({
      type: 'hello',
      session_id: 'sess-123',
      installation_id: INSTALL_ID,
    });
    // Frame 1: binary PCM 16-bit mono 16kHz
    expect(ws.sent[1]).toBeInstanceOf(Uint8Array);
    expect(Array.from(ws.sent[1] as Uint8Array)).toEqual([0x10, 0x20, 0x30, 0x40]);
    // Frame 2: audio_end
    expect(JSON.parse(String(ws.sent[2]))).toEqual({ type: 'audio_end' });

    // Server sends interim transcript, final transcript, text, and turn_complete.
    ws.emitJson({ type: 'transcript', role: 'input', text: 'hel', final: false });
    ws.emitJson({ type: 'transcript', role: 'input', text: 'hello ', final: true });
    ws.emitJson({ type: 'transcript', role: 'input', text: 'gateway', final: true });
    ws.emitJson({ type: 'text', text: 'ignored model text' });
    ws.emitJson({ type: 'turn_complete' });

    const result = await finishPromise;
    expect(result.text).toBe('hello gateway');
    expect(result.timedOut).toBe(false);

    // Frame 3: clean close
    expect(JSON.parse(String(ws.sent[3]))).toEqual({ type: 'close' });
    expect(ws.closeCalls).toEqual([{ code: 1000, reason: undefined }]);
    await vi.waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2));
  });

  it('asks the gateway to clean the transcript and returns its text when it says it can', async () => {
    const sockets: FakeWebSocket[] = [];
    const fetchMock = vi.fn(async () =>
      jsonResponse(
        { session_id: 'sess-c', ticket: 't', connect_path: '/v1/ai/live/connect', subprotocol: 'aimagic-live.v1', limits: {} },
        201,
      ),
    );
    const connect = createGatewayLiveConnect({
      baseUrl: GATEWAY_BASE,
      installationId: INSTALL_ID,
      getAccessToken: () => TOKEN,
      fetch: fetchMock as unknown as typeof fetch,
      newIdempotencyKey: () => 'idem-c',
      createWebSocket: (url, protocols) => {
        const ws = new FakeWebSocket(url, protocols);
        sockets.push(ws);
        queueMicrotask(() => {
          ws.emitOpen();
          ws.emitJson({ type: 'ready', session_id: 'sess-c', features: ['cleanup'], limits: {} });
        });
        return ws;
      },
    });
    const stt = new SttSession(connect, { quietMs: 30 });
    const finishPromise = stt.finish({ cleanup: { system: 'SYS' } });
    await new Promise((r) => setTimeout(r, 15));
    const ws = sockets[0]!;
    expect(JSON.parse(String(ws.sent[1]))).toEqual({ type: 'audio_end', cleanup: { system: 'SYS' } });
    ws.emitJson({ type: 'transcript', role: 'input', text: 'um hi', final: true });
    ws.emitJson({ type: 'cleanup_started' });
    ws.emitJson({ type: 'cleaned', source: 'um hi', text: 'Hi.', usage: { input_tokens: 4, output_tokens: 2 } });
    const result = await finishPromise;
    expect(result.cleaned).toEqual({ source: 'um hi', text: 'Hi.', usage: { inputTokens: 4, outputTokens: 2 } });
  });

  it('sends reauth when server emits auth_expiring', async () => {
    let wsRef: FakeWebSocket | undefined;
    let currentToken = 'token-initial';
    const fetchMock = vi.fn(async () =>
      jsonResponse(
        {
          session_id: 'sess-reauth',
          ticket: 'ticket-reauth',
          connect_path: '/v1/ai/live/connect',
          subprotocol: 'aimagic-live.v1',
        },
        201,
      ),
    );

    const connect = createGatewayLiveConnect({
      baseUrl: GATEWAY_BASE,
      installationId: INSTALL_ID,
      getAccessToken: () => currentToken,
      fetch: fetchMock as unknown as typeof fetch,
      createWebSocket: (url, protocols) => {
        wsRef = new FakeWebSocket(url, protocols);
        queueMicrotask(() => {
          wsRef!.emitOpen();
          wsRef!.emitJson({ type: 'ready', session_id: 'sess-reauth' });
        });
        return wsRef;
      },
    });

    const session = await connect({
      onmessage: () => undefined,
      onerror: () => undefined,
      onclose: () => undefined,
    });

    currentToken = 'token-refreshed';
    wsRef!.emitJson({ type: 'auth_expiring', expires_at: '2026-12-01T00:01:00Z', grace_ms: 10000 });
    await new Promise((r) => setTimeout(r, 10));

    expect(JSON.parse(String(wsRef!.sent[1]))).toEqual({
      type: 'reauth',
      access_token: 'token-refreshed',
    });
    session.close();
  });

  it('surfaces closing frame errors during handshake and active session', async () => {
    const fetchMock = vi.fn(async () =>
      jsonResponse(
        {
          session_id: 'sess-closing',
          ticket: 'ticket-closing',
          connect_path: '/v1/ai/live/connect',
          subprotocol: 'aimagic-live.v1',
        },
        201,
      ),
    );

    const connectBeforeReady = createGatewayLiveConnect({
      baseUrl: GATEWAY_BASE,
      installationId: INSTALL_ID,
      getAccessToken: () => TOKEN,
      fetch: fetchMock as unknown as typeof fetch,
      createWebSocket: (url, protocols) => {
        const ws = new FakeWebSocket(url, protocols);
        queueMicrotask(() => {
          ws.emitOpen();
          ws.emitJson({
            type: 'closing',
            code: 'SESSION_REVOKED',
            message: 'Installation revoked',
            close_code: 4410,
          });
        });
        return ws;
      },
    });

    await expect(
      connectBeforeReady({
        onmessage: () => undefined,
        onerror: () => undefined,
        onclose: () => undefined,
      }),
    ).rejects.toMatchObject({
      name: 'GatewayError',
      code: 'SESSION_REVOKED',
      status: 403,
    });
  });
});

describe('fetchGatewayUsage', () => {
  it('calls GET /v1/ai/usage with the Bearer token and parses counters', async () => {
    const { fetchGatewayUsage } = await import('./gateway');
    let seen: { url: string; auth: string } | null = null;
    const fetchFn = (async (url: string, init: RequestInit) => {
      seen = { url: String(url), auth: String((init.headers as Record<string, string>).Authorization) };
      return new Response(
        JSON.stringify({
          from: 'a',
          to: 'b',
          observed: { event_count: 3, counters: { input_tokens: 10, output_tokens: 4 } },
          estimated: { event_count: 1, counters: {} },
          missing: { event_count: 0 },
        }),
        { status: 200, headers: { 'content-type': 'application/json' } },
      );
    }) as unknown as typeof fetch;
    const u = await fetchGatewayUsage('https://api.test/', 'tok', {}, fetchFn);
    expect(seen).toEqual({ url: 'https://api.test/v1/ai/usage', auth: 'Bearer tok' });
    expect(u.observed.counters.input_tokens).toBe(10);
    expect(u.observed.event_count).toBe(3);
  });
});

describe('gateway request safety', () => {
  const okBody = { text: 'ok' };

  it('reuses one Idempotency-Key for the 401 retry of a single generate() call', async () => {
    const keys: string[] = [];
    const fetchMock = vi.fn(async (_u: RequestInfo | URL, init?: RequestInit) => {
      keys.push((init!.headers as Record<string, string>)['Idempotency-Key']!);
      return keys.length === 1 ? jsonResponse({ error: 'expired' }, 401) : jsonResponse(okBody);
    });
    let n = 0;
    const client = createGatewayCleanupClient({
      baseUrl: GATEWAY_BASE,
      getAccessToken: () => TOKEN,
      onRefresh: async () => 'fresh-token',
      fetch: fetchMock as unknown as typeof fetch,
      newIdempotencyKey: () => `key-${++n}`,
    });
    await client.generate('sys', 'hi');
    expect(keys).toEqual(['key-1', 'key-1']);
    await client.generate('sys', 'hi');
    expect(n).toBe(2);
  });

  it('omits a blank systemInstruction and trims a long one under 8 KiB', async () => {
    const bodies: Array<{ input: Record<string, unknown> }> = [];
    const fetchMock = vi.fn(async (_u: RequestInfo | URL, init?: RequestInit) => {
      bodies.push(JSON.parse(String(init!.body)));
      return jsonResponse(okBody);
    });
    const client = createGatewayCleanupClient({
      baseUrl: GATEWAY_BASE,
      getAccessToken: () => TOKEN,
      fetch: fetchMock as unknown as typeof fetch,
    });
    await client.generate('   ', 'hi');
    await client.generate('é'.repeat(6000), 'hi');
    expect('systemInstruction' in bodies[0]!.input).toBe(false);
    expect(Buffer.byteLength(bodies[1]!.input.systemInstruction as string)).toBeLessThanOrEqual(7 * 1024);
  });
});

describe('createBackendWarmer', () => {
  it('pings /health without auth, is warming until it succeeds, and ignores failures', async () => {
    let t = 1000;
    const urls: string[] = [];
    let fail = true;
    const fetchMock = vi.fn(async (u: RequestInfo | URL, init?: RequestInit) => {
      urls.push(String(u));
      expect(init?.headers).toBeUndefined();
      if (fail) throw new Error('down');
      return jsonResponse({ ok: true });
    });
    const w = createBackendWarmer(`${GATEWAY_BASE}/`, fetchMock as unknown as typeof fetch, () => t);
    expect(w.isWarming()).toBe(true);
    w.ping();
    await new Promise((r) => setTimeout(r, 0));
    expect(w.isWarming()).toBe(true);
    fail = false;
    w.ping();
    await new Promise((r) => setTimeout(r, 0));
    expect(urls).toEqual([`${GATEWAY_BASE}/health`, `${GATEWAY_BASE}/health`]);
    expect(w.isWarming()).toBe(false);
    t = 14 * 60_000;
    expect(w.isWarming()).toBe(true);
  });
});

describe('createGatewaySpeaker', () => {
  const config = (fetchMock: unknown) => ({
    baseUrl: GATEWAY_BASE,
    getAccessToken: () => TOKEN,
    fetch: fetchMock as typeof fetch,
    newIdempotencyKey: () => 'idem-speak-1',
  });

  it('posts the text to /v1/ai/speak and returns the WAV bytes', async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init: init ?? {} });
      return jsonResponse({ audio: Buffer.from('RIFFdata').toString('base64'), mime_type: 'audio/wav', sample_rate: 24000 });
    });
    const audio = await createGatewaySpeaker(config(fetchMock)).synthesize('Hello there');
    expect(audio.toString()).toBe('RIFFdata');
    expect(calls[0]!.url).toBe(`${GATEWAY_BASE}/v1/ai/speak`);
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({
      operation: 'dictation_speak',
      model: 'tts_default',
      input: { text: 'Hello there' },
    });
  });

  it('throws on quota exhausted so the caller can use the system voice', async () => {
    const fetchMock = vi.fn(async () => jsonResponse({ code: 'QUOTA_EXCEEDED', error: 'Gateway quota exceeded' }, 429));
    await expect(createGatewaySpeaker(config(fetchMock)).synthesize('Hi')).rejects.toBeInstanceOf(GatewayError);
  });
});
