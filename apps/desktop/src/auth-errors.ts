import { GatewayError } from '@flow/core';

/** Friendly text for a sign-in failure. Never returns server JSON, tokens or codes. */
export function friendlyAuthError(e: unknown): string {
  if (e instanceof GatewayError) {
    switch (e.code) {
      case 'NOT_WHITELISTED':
        return 'This email is not approved yet.';
      case 'REGISTRATION_DISABLED':
        return 'Sign-ins are paused by the administrator.';
      case 'RATE_LIMITED':
        return 'Too many attempts. Try again in a minute.';
      case 'OTP_INVALID':
        return 'That code is not right or has expired. Check it or request a new one.';
      case 'EMAIL_ERROR':
        return 'We could not send the email. Try again in a moment.';
      case 'ACCOUNT_UNAVAILABLE':
        return 'This account is not available.';
      case 'INVALID_REQUEST':
        return 'Check the details and try again.';
    }
    if (e.status === 429) return 'Too many attempts. Try again in a minute.';
    if (e.status === 400 || e.status === 401) return 'That code is not right or has expired. Check it or request a new one.';
    if (e.status !== undefined && e.status >= 500) return 'The service is having trouble. Try again soon.';
    return 'Could not sign in. Try again.';
  }
  // fetch rejects with a TypeError when there is no network.
  if (e instanceof TypeError || (e instanceof Error && /fetch|network|ENOTFOUND|ECONN/i.test(e.message)))
    return 'You appear to be offline. Check your connection and try again.';
  return 'Could not sign in. Try again.';
}
