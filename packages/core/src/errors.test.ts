import { describe, expect, it } from 'vitest';
import { classifyError, friendlyMessage } from './errors';
import { processTranscript } from './pipeline';
import { defaultConfig, migrateConfig } from './config';

describe('classifyError', () => {
  it.each([
    [
      new Error('{"error":{"message":"API key not valid. Please pass a valid API key."}}'),
      'bad-key',
    ],
    [Object.assign(new Error('x'), { status: 403 }), 'bad-key'],
    [new Error('429 RESOURCE_EXHAUSTED'), 'quota'],
    [new Error('getaddrinfo ENOTFOUND generativelanguage.googleapis.com'), 'network'],
    [new TypeError('fetch failed'), 'network'],
    [new Error('boom'), 'other'],
  ])('%s -> %s', (e, kind) => {
    expect(classifyError(e)).toBe(kind);
  });

  it('gives a message for each kind', () => {
    expect(friendlyMessage(new Error('RESOURCE_EXHAUSTED'))).toMatch(/rate limit/i);
  });

  it('branches on gateway status and timeouts', () => {
    const st = (status: number) => Object.assign(new Error('x'), { status });
    expect(friendlyMessage(st(401))).toMatch(/sign in again/i);
    expect(friendlyMessage(st(403))).toMatch(/does not have access/i);
    expect(friendlyMessage(st(429))).toBe('Rate limit, retry shortly.');
    expect(friendlyMessage(st(503))).toMatch(/waking up or unavailable/);
    expect(classifyError(Object.assign(new Error('t'), { name: 'TimeoutError' }))).toBe('unavailable');
  });
});

describe('cleanup retry', () => {
  it('retries a transient failure once, not a bad key', async () => {
    let calls = 0;
    const flaky = {
      generate: async () => {
        if (calls++ === 0) throw new Error('fetch failed');
        return 'Hello.';
      },
    };
    expect(await processTranscript('hello', { config: defaultConfig(), client: flaky })).toEqual({
      kind: 'insert',
      text: 'Hello.',
    });
    expect(calls).toBe(2);

    let n = 0;
    const errs: unknown[] = [];
    const badKey = {
      generate: async () => {
        n++;
        throw new Error('API key not valid');
      },
    };
    const r = await processTranscript('hello', {
      config: defaultConfig(),
      client: badKey,
      onError: (e) => errs.push(e),
    });
    expect(r).toMatchObject({ kind: 'insert', text: 'hello', warning: 'Session expired. Please sign in again.' });
    expect(n).toBe(1);
    expect(errs).toHaveLength(1);
  });
});

describe('cold backend', () => {
  it('retries a timeout with a fresh budget and surfaces a warning when raw text is used', async () => {
    let calls = 0;
    const slowThenOk = {
      generate: (_s: string, _u: string, signal?: AbortSignal) => {
        if (calls++ > 0) return Promise.resolve('Hello.');
        return new Promise<string>((_, rej) =>
          signal!.addEventListener('abort', () => rej(Object.assign(new Error('aborted'), { name: 'AbortError' }))),
        );
      },
    };
    const r = await processTranscript('hello', {
      config: defaultConfig(),
      client: slowThenOk,
      timeoutMs: 20,
      retryDelayMs: 1,
    });
    expect(r).toEqual({ kind: 'insert', text: 'Hello.' });
    expect(calls).toBe(2);

    const down = { generate: async () => { throw Object.assign(new Error('x'), { status: 503 }); } };
    const raw = await processTranscript('hello', { config: defaultConfig(), client: down, retryDelayMs: 1 });
    expect(raw).toMatchObject({ kind: 'insert', text: 'hello', warning: expect.stringMatching(/unavailable/) });
  });
});

describe('app settings migration', () => {
  it('keeps valid values and rejects bad ones', () => {
    const c = migrateConfig({
      app: { hotkey: 'F9', mode: 'toggle', micDeviceId: 5, autostart: true },
    });
    expect(c.app).toEqual({
      hotkey: 'F9',
      mode: 'toggle',
      micDeviceId: '',
      autostart: true,
      recentApps: [],
      sttUsdPerHour: 0.54,
      keepHistory: true,
      guideDismissed: false,
      keyTested: false,
      micChecked: false,
      tipsSeen: false,
      commandHotkey: 'Ctrl+Alt+E',
      askHotkey: 'Ctrl+Alt+Q',
      askUsesNotes: true,
      useWindowContext: true,
      soundCues: true,
      muteWhileDictating: false,
      overlay: 'always',
      overlayPos: null,
    });
    expect(migrateConfig({ app: { mode: 'x' } }).app.mode).toBe('hold');
  });
});

describe('overlay settings migration', () => {
  it('keeps a valid position and mode, drops junk', () => {
    const ok = migrateConfig({ app: { overlay: 'active', overlayPos: { x: 10.4, y: 20 } } });
    expect(ok.app.overlay).toBe('active');
    expect(ok.app.overlayPos).toEqual({ x: 10, y: 20 });
    const bad = migrateConfig({ app: { overlay: 'x', overlayPos: { x: 'a', y: NaN } } });
    expect(bad.app.overlay).toBe('always');
    expect(bad.app.overlayPos).toBeNull();
  });
});
