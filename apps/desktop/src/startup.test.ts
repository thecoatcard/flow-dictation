import { describe, expect, it, vi } from 'vitest';
import { GatewayError } from '@flow/core';
import { friendlyAuthError } from './auth-errors';
import { aiAllowed, resolveStartup, SIGN_IN_PROMPT, type StartupAuth } from './startup';

function fake(over: Partial<{ signedIn: boolean; expired: boolean; revoke: boolean }> = {}) {
  const state = { signedIn: over.signedIn ?? true, expired: over.expired ?? false };
  const refresh = vi.fn(async () => {
    if (over.revoke) state.signedIn = false;
    else state.expired = false;
    return over.revoke ? null : 'at-new';
  });
  const auth: StartupAuth = {
    isSignedIn: () => state.signedIn,
    needsRefresh: () => state.expired,
    refresh,
  };
  return { auth, refresh };
}

describe('startup decision', () => {
  it('valid session -> ready, no refresh', async () => {
    const { auth, refresh } = fake();
    expect(await resolveStartup(auth)).toBe('ready');
    expect(refresh).not.toHaveBeenCalled();
  });

  it('expired session -> refresh, then ready', async () => {
    const { auth, refresh } = fake({ expired: true });
    expect(await resolveStartup(auth)).toBe('ready');
    expect(refresh).toHaveBeenCalledOnce();
  });

  it('expired and revoked -> sign-in window', async () => {
    const { auth } = fake({ expired: true, revoke: true });
    expect(await resolveStartup(auth)).toBe('sign-in');
  });

  it('no session -> sign-in window, no refresh', async () => {
    const { auth, refresh } = fake({ signedIn: false });
    expect(await resolveStartup(auth)).toBe('sign-in');
    expect(refresh).not.toHaveBeenCalled();
  });
});

describe('AI gate before sign-in', () => {
  it('blocks and shows the sign-in window when signed out', () => {
    const show = vi.fn();
    expect(aiAllowed({ isSignedIn: () => false }, show)).toBe(false);
    expect(show).toHaveBeenCalledOnce();
    expect(SIGN_IN_PROMPT).toBe('Sign in to continue');
  });

  it('allows when signed in', () => {
    const show = vi.fn();
    expect(aiAllowed({ isSignedIn: () => true }, show)).toBe(true);
    expect(show).not.toHaveBeenCalled();
  });
});

describe('friendly sign-in errors', () => {
  const e = (code: string | undefined, status: number) => new GatewayError('{"raw":"json"}', { code, status });
  it('maps known codes', () => {
    expect(friendlyAuthError(e('NOT_WHITELISTED', 403))).toBe('This email is not approved yet.');
    expect(friendlyAuthError(e('REGISTRATION_DISABLED', 403))).toBe('Sign-ins are paused by the administrator.');
    expect(friendlyAuthError(e('RATE_LIMITED', 429))).toBe('Too many attempts. Try again in a minute.');
    expect(friendlyAuthError(e(undefined, 429))).toBe('Too many attempts. Try again in a minute.');
    expect(friendlyAuthError(e('OTP_INVALID', 401))).toMatch(/not right or has expired/);
  });
  it('maps offline and hides raw text', () => {
    expect(friendlyAuthError(new TypeError('fetch failed'))).toMatch(/offline/);
    expect(friendlyAuthError(e('WEIRD', 418))).not.toMatch(/raw/);
  });
});
