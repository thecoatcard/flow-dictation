import {
  GatewayError,
  logoutGatewaySession,
  refreshGatewaySession,
  verifyOtpAndCreateSession,
  type GatewayAuthSession,
  type GatewayClientConfig,
  type GatewayPlatform,
} from '@flow/core';

export interface GatewaySessionConfig {
  baseUrl: string;
  email?: string;
  installationId: string;
  accessToken: string;
  refreshToken?: string;
  /** Epoch ms when the access token expires. Used to refresh before it fails. */
  accessExpiresAt?: number;
}

/** Where the session lives at rest. The real one is encrypted with safeStorage. */
export interface SessionStore {
  get(): GatewaySessionConfig | null;
  set(session: GatewaySessionConfig): void;
  clear(): void;
}

export const SIGN_IN_REQUIRED_MSG = 'Please sign in to AiMagic first.';

/** Refresh this long before the access token expires. */
const REFRESH_SKEW_MS = 60_000;

function toStored(
  baseUrl: string,
  s: GatewayAuthSession,
  fallbackEmail: string | undefined,
  now: number,
): GatewaySessionConfig {
  return {
    baseUrl,
    email: s.user.email || fallbackEmail,
    installationId: s.installationId,
    accessToken: s.accessToken,
    refreshToken: s.refreshToken,
    accessExpiresAt: now + Math.max(0, s.accessExpiresIn) * 1000,
  };
}

/**
 * Owns the sign-in state: the gate every AI path must pass, single-flight token refresh,
 * and sign-out that revokes on the server. Tokens never leave this class except as headers.
 */
export class GatewaySessionManager {
  private inFlight: Promise<string | null> | null = null;

  constructor(
    private readonly store: SessionStore,
    private readonly fetchFn: typeof fetch = globalThis.fetch,
    private readonly now: () => number = Date.now,
    /** When set, a stored session for any other base URL is ignored (the user signs in again). */
    private readonly allowedBaseUrls?: readonly string[],
  ) {}

  private current(): GatewaySessionConfig | null {
    const s = this.store.get();
    if (!s || !this.allowedBaseUrls) return s;
    const norm = (u: string) => u.trim().replace(/\/+$/, '');
    return this.allowedBaseUrls.some((u) => norm(u) === norm(s.baseUrl)) ? s : null;
  }

  isSignedIn(): boolean {
    return this.current() !== null;
  }

  /** True when a session exists but its access token is expired or about to expire. */
  needsRefresh(): boolean {
    const s = this.current();
    return !!s?.refreshToken && !!s.accessExpiresAt && s.accessExpiresAt - this.now() < REFRESH_SKEW_MS;
  }

  /** The sign-in gate. Throws when there is no session. */
  require(): GatewaySessionConfig {
    const s = this.current();
    if (!s) throw new Error(SIGN_IN_REQUIRED_MSG);
    return s;
  }

  async signIn(
    baseUrl: string,
    params: {
      email: string;
      otp: string;
      platform: GatewayPlatform;
      version: string;
      referralCode?: string;
    },
  ): Promise<GatewaySessionConfig> {
    const session = await verifyOtpAndCreateSession(
      baseUrl,
      { ...params, product: 'dictation' },
      this.fetchFn,
    );
    const stored = toStored(baseUrl.trim().replace(/\/+$/, ''), session, params.email, this.now());
    this.store.set(stored);
    return stored;
  }

  /** Rotates tokens. Returns the new access token, or null on failure. Clears the session if revoked. */
  refresh(): Promise<string | null> {
    if (this.inFlight) return this.inFlight;
    this.inFlight = (async () => {
      const s = this.current();
      if (!s?.refreshToken) return null;
      try {
        const r = await refreshGatewaySession(
          s.baseUrl,
          { refreshToken: s.refreshToken, installationId: s.installationId },
          this.fetchFn,
        );
        if (this.current()?.refreshToken !== s.refreshToken) return null;
        this.store.set(toStored(s.baseUrl, r, s.email, this.now()));
        return r.accessToken;
      } catch (err) {
        if (this.current()?.refreshToken === s.refreshToken && err instanceof GatewayError && (err.status === 401 || err.status === 403)) {
          this.store.clear();
        }
        return null;
      }
    })().finally(() => {
      this.inFlight = null;
    });
    return this.inFlight;
  }

  /** Current access token, refreshed first when it is about to expire. */
  async accessToken(): Promise<string> {
    let s = this.require();
    if (s.accessExpiresAt && s.refreshToken && s.accessExpiresAt - this.now() < REFRESH_SKEW_MS) {
      await this.refresh();
      s = this.require();
    }
    return s.accessToken;
  }

  clientConfig(): GatewayClientConfig {
    const s = this.require();
    const checkSession = () => {
      const current = this.require();
      if (current.baseUrl !== s.baseUrl || current.installationId !== s.installationId)
        throw new Error(SIGN_IN_REQUIRED_MSG);
    };
    return {
      baseUrl: s.baseUrl,
      installationId: s.installationId,
      getAccessToken: async () => {
        checkSession();
        const token = await this.accessToken();
        checkSession();
        return token;
      },
      onRefresh: async () => {
        checkSession();
        const token = await this.refresh();
        checkSession();
        return token;
      },
      fetch: this.fetchFn,
    };
  }

  /** Runs a call with the access token, refreshing once on 401. */
  async call<T>(fn: (baseUrl: string, accessToken: string) => Promise<T>): Promise<T> {
    const config = this.clientConfig();
    try {
      return await fn(config.baseUrl, await config.getAccessToken());
    } catch (err) {
      if (err instanceof GatewayError && err.status === 401) {
        const fresh = await config.onRefresh?.();
        if (fresh) return await fn(config.baseUrl, fresh);
      }
      throw err;
    }
  }

  /** Revokes the session on the server (best effort) and always clears local state. */
  async logout(): Promise<void> {
    const s = this.current();
    this.store.clear();
    try {
      if (s?.refreshToken) {
        await logoutGatewaySession(
          s.baseUrl,
          { refreshToken: s.refreshToken, installationId: s.installationId },
          this.fetchFn,
        );
      }
    } catch {
      // Offline or already revoked: still sign out locally.
    }
  }
}
