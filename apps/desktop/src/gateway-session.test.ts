import { describe, expect, it } from 'vitest';
import {
  GatewaySessionManager,
  SIGN_IN_REQUIRED_MSG,
  type GatewaySessionConfig,
  type SessionStore,
} from './gateway-session';

const BASE = 'https://api.test';
const RT1 = 'r'.repeat(40);
const RT2 = 's'.repeat(40);

function memoryStore(initial: GatewaySessionConfig | null = null) {
  let value = initial;
  const store: SessionStore & { value(): GatewaySessionConfig | null } = {
    get: () => value,
    set: (s) => void (value = s),
    clear: () => void (value = null),
    value: () => value,
  };
  return store;
}

const session = (over: Partial<GatewaySessionConfig> = {}): GatewaySessionConfig => ({
  baseUrl: BASE,
  email: 'a@b.co',
  installationId: 'inst-12345',
  accessToken: 'at-old',
  refreshToken: RT1,
  ...over,
});

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

const sessionBody = (access: string, refresh: string) => ({
  installation_id: 'inst-12345',
  product: 'dictation',
  access_token: access,
  access_expires_in: 900,
  refresh_token: refresh,
  refresh_expires_at: '2030-01-01T00:00:00Z',
  user: { email: 'a@b.co' },
});

describe('sign-in gate', () => {
  it('blocks AI paths when signed out', () => {
    const m = new GatewaySessionManager(memoryStore());
    expect(m.isSignedIn()).toBe(false);
    expect(() => m.require()).toThrow(SIGN_IN_REQUIRED_MSG);
    expect(() => m.clientConfig()).toThrow(SIGN_IN_REQUIRED_MSG);
  });

  it('ignores a stored session whose base URL is not an allowed one', () => {
    const store = memoryStore(session({ baseUrl: 'https://old.example' }));
    const m = new GatewaySessionManager(store, undefined, undefined, [BASE + '/']);
    expect(m.isSignedIn()).toBe(false);
    expect(new GatewaySessionManager(memoryStore(session()), undefined, undefined, [BASE + '/']).isSignedIn()).toBe(true);
  });

  it('passes once a session is stored', () => {
    const m = new GatewaySessionManager(memoryStore(session()));
    expect(m.isSignedIn()).toBe(true);
    expect(m.clientConfig().baseUrl).toBe(BASE);
  });
});

describe('sign in', () => {
  it('verifies the OTP, creates a dictation installation and stores the session', async () => {
    const calls: Array<{ url: string; body: Record<string, unknown> }> = [];
    const fetchFn = (async (url: string, init: RequestInit) => {
      calls.push({ url: String(url), body: JSON.parse(String(init.body)) });
      if (String(url).endsWith('/auth/verify')) return json(200, { token: 'legacy', user: { email: 'a@b.co' } });
      return json(200, sessionBody('at-new', RT1));
    }) as unknown as typeof fetch;
    const store = memoryStore();
    const m = new GatewaySessionManager(store, fetchFn, () => 1000);
    await m.signIn(BASE + '/', { email: 'a@b.co', otp: '123456', platform: 'windows', version: '1.0.0' });
    expect(calls.map((c) => c.url)).toEqual([
      `${BASE}/auth/verify`,
      `${BASE}/auth/v2/installations/session`,
    ]);
    expect(calls[0]!.body.client).toBe('dictation');
    expect(calls[1]!.body.product).toBe('dictation');
    expect(store.value()).toMatchObject({
      baseUrl: BASE,
      accessToken: 'at-new',
      refreshToken: RT1,
      accessExpiresAt: 1000 + 900 * 1000,
    });
  });
});

describe('token refresh', () => {
  it('refreshes once on 401 and retries with the new token', async () => {
    let refreshCalls = 0;
    const fetchFn = (async (url: string) => {
      if (String(url).endsWith('/refresh')) {
        refreshCalls++;
        return json(200, sessionBody('at-new', RT2));
      }
      return json(500, {});
    }) as unknown as typeof fetch;
    const store = memoryStore(session());
    const m = new GatewaySessionManager(store, fetchFn);
    const { GatewayError } = await import('@flow/core');
    const seen: string[] = [];
    const out = await m.call(async (_base, token) => {
      seen.push(token);
      if (token === 'at-old') throw new GatewayError('expired', { status: 401 });
      return 'ok';
    });
    expect(out).toBe('ok');
    expect(seen).toEqual(['at-old', 'at-new']);
    expect(refreshCalls).toBe(1);
    expect(store.value()?.refreshToken).toBe(RT2);
  });

  it('discards a refresh response arriving after logout', async () => {
    let reply!: (res: Response) => void;
    const fetchFn: typeof fetch = async url => String(url).endsWith('/refresh')
      ? new Promise(resolve => { reply = resolve; })
      : json(200, { logged_out: true });
    const store = memoryStore(session());
    const manager = new GatewaySessionManager(store, fetchFn);
    const refresh = manager.refresh();
    await manager.logout();
    reply(json(200, sessionBody('at-new', RT2)));
    expect(await refresh).toBeNull();
    expect(store.value()).toBeNull();
  });

  it('keeps existing clients bound to their installation after account switching', async () => {
    const store = memoryStore(session());
    const client = new GatewaySessionManager(store).clientConfig();
    store.set(session({ installationId: 'other-installation', accessToken: 'other' }));
    await expect(client.getAccessToken()).rejects.toThrow(SIGN_IN_REQUIRED_MSG);
    await expect(client.onRefresh?.()).rejects.toThrow(SIGN_IN_REQUIRED_MSG);
  });

  it('shares one refresh between concurrent callers', async () => {
    let refreshCalls = 0;
    const fetchFn = (async () => {
      refreshCalls++;
      return json(200, sessionBody('at-new', RT2));
    }) as unknown as typeof fetch;
    const m = new GatewaySessionManager(memoryStore(session()), fetchFn);
    const [a, b] = await Promise.all([m.refresh(), m.refresh()]);
    expect([a, b]).toEqual(['at-new', 'at-new']);
    expect(refreshCalls).toBe(1);
  });

  it('refreshes before use when the access token is about to expire', async () => {
    const fetchFn = (async () => json(200, sessionBody('at-fresh', RT2))) as unknown as typeof fetch;
    const m = new GatewaySessionManager(
      memoryStore(session({ accessExpiresAt: 10_000 })),
      fetchFn,
      () => 9_000,
    );
    expect(await m.accessToken()).toBe('at-fresh');
  });

  it('signs out locally when the refresh token is rejected', async () => {
    const fetchFn = (async () => json(401, { error: 'invalid_refresh' })) as unknown as typeof fetch;
    const store = memoryStore(session());
    const m = new GatewaySessionManager(store, fetchFn);
    expect(await m.refresh()).toBeNull();
    expect(store.value()).toBeNull();
    expect(() => m.require()).toThrow(SIGN_IN_REQUIRED_MSG);
  });

  it('keeps the session when the network is down', async () => {
    const fetchFn = (async () => {
      throw new TypeError('fetch failed');
    }) as unknown as typeof fetch;
    const store = memoryStore(session());
    const m = new GatewaySessionManager(store, fetchFn);
    expect(await m.refresh()).toBeNull();
    expect(store.value()).not.toBeNull();
  });
});

describe('logout', () => {
  it('revokes on the server and clears local state', async () => {
    const calls: Array<{ url: string; body: Record<string, unknown> }> = [];
    const fetchFn = (async (url: string, init: RequestInit) => {
      calls.push({ url: String(url), body: JSON.parse(String(init.body)) });
      return json(200, { logged_out: true });
    }) as unknown as typeof fetch;
    const store = memoryStore(session());
    await new GatewaySessionManager(store, fetchFn).logout();
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe(`${BASE}/auth/v2/installations/logout`);
    expect(calls[0]!.body).toEqual({ refresh_token: RT1, installation_id: 'inst-12345' });
    expect(store.value()).toBeNull();
  });

  it('clears local state even when the server call fails', async () => {
    const fetchFn = (async () => {
      throw new TypeError('offline');
    }) as unknown as typeof fetch;
    const store = memoryStore(session());
    await new GatewaySessionManager(store, fetchFn).logout();
    expect(store.value()).toBeNull();
  });
});
