import { describe, expect, it, vi } from 'vitest';
import type { CleanupClient } from './cleanup';
import { defaultConfig } from './config';
import { cleanupSystemFor, processTranscript } from './pipeline';
import { SttSession, type LiveConnect, type LiveHandlers, type LiveServerMessage } from './stt';

const msg = (c: LiveServerMessage['serverContent']): LiveServerMessage => ({ serverContent: c });

/** A live session whose gateway can clean the transcript. `script` runs when the audio ends. */
function gatewaySession(script: (h: LiveHandlers) => void, supportsCleanup = true) {
  const sent: Array<Record<string, unknown>> = [];
  const connect: LiveConnect = async (h) => ({
    supportsCleanup,
    sendRealtimeInput: (p) => {
      sent.push(p as Record<string, unknown>);
      if (p.audioStreamEnd) setTimeout(() => script(h), 5);
    },
    close: () => undefined,
  });
  return { connect, sent };
}

describe('gateway side cleanup (SttSession)', () => {
  it('sends the instruction with the end of the audio and returns the cleaned text', async () => {
    const g = gatewaySession((h) => {
      h.onmessage(msg({ inputTranscription: { text: 'um hello there' } }));
      h.onmessage(msg({ cleanupStarted: true }));
      setTimeout(() => h.onmessage(msg({ cleaned: { source: 'um hello there', text: 'Hello there.', usage: { inputTokens: 5, outputTokens: 3 } } })), 20);
    });
    const r = await new SttSession(g.connect, { quietMs: 30 }).finish({ cleanup: { system: 'SYS' } });
    expect(g.sent.at(-1)).toMatchObject({ audioStreamEnd: true, cleanup: { system: 'SYS' } });
    expect(r.cleaned).toMatchObject({ source: 'um hello there', text: 'Hello there.' });
    expect(r.cleanedMs).toBeGreaterThanOrEqual(0);
  });

  it('does not send the instruction when the gateway cannot clean', async () => {
    const g = gatewaySession((h) => h.onmessage(msg({ inputTranscription: { text: 'hi' }, turnComplete: true })), false);
    const r = await new SttSession(g.connect).finish({ cleanup: { system: 'SYS' } });
    expect(g.sent.at(-1)).toEqual({ audioStreamEnd: true });
    expect(r.cleaned).toBeUndefined();
  });

  it('stops waiting for cleaned text after the wait limit', async () => {
    const g = gatewaySession((h) => {
      h.onmessage(msg({ inputTranscription: { text: 'hi there' } }));
      h.onmessage(msg({ cleanupStarted: true }));
    });
    const t0 = Date.now();
    const r = await new SttSession(g.connect, { quietMs: 30, cleanedWaitMs: 80 }).finish({ cleanup: { system: 'SYS' } });
    expect(r).toMatchObject({ text: 'hi there' });
    expect(r.cleaned).toBeUndefined();
    expect(Date.now() - t0).toBeLessThan(1500);
  });
});

describe('gateway side cleanup (pipeline)', () => {
  const config = { ...defaultConfig(), cleanupLevel: 'light' as const };
  const system = cleanupSystemFor(config, undefined, {})!;
  const client = (out: string): CleanupClient & { generate: ReturnType<typeof vi.fn> } => ({ generate: vi.fn(async () => out) });

  it('builds an instruction, and none when cleanup is off', () => {
    expect(typeof system).toBe('string');
    expect(cleanupSystemFor({ ...config, cleanupLevel: 'none' })).toBeNull();
  });

  it('uses the gateway text when source and instruction match, without a second request', async () => {
    const c = client('from client');
    const onGatewayUsage = vi.fn();
    const r = await processTranscript('um hello there', {
      config, client: c, onGatewayUsage,
      serverCleaned: { source: 'um hello there', text: 'Hello there.', system, usage: { inputTokens: 5, outputTokens: 3 } },
    });
    expect(r).toMatchObject({ kind: 'insert', text: 'Hello there.' });
    expect(c.generate).not.toHaveBeenCalled();
    expect(onGatewayUsage).toHaveBeenCalledWith({ inputTokens: 5, outputTokens: 3 });
  });

  it('cleans again when the instruction or text differs', async () => {
    const c = client('Hello there.');
    await processTranscript('um hello there', {
      config, client: c,
      serverCleaned: { source: 'um hello there', text: 'Other.', system: 'different instruction' },
    });
    expect(c.generate).toHaveBeenCalledTimes(1);
    const c2 = client('Hello there.');
    await processTranscript('um hello there', {
      config, client: c2,
      serverCleaned: { source: 'something else', text: 'Other.', system },
    });
    expect(c2.generate).toHaveBeenCalledTimes(1);
  });
});
