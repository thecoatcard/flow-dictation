export type ErrorKind = 'bad-key' | 'quota' | 'unavailable' | 'network' | 'other';

/** Sort an API/transport failure into something the user can act on. Gateway status and code win over text. */
export function classifyError(e: unknown): ErrorKind {
  const obj = typeof e === 'object' && e !== null ? (e as { status?: unknown; code?: unknown; name?: unknown }) : {};
  const status = typeof obj.status === 'number' ? obj.status : undefined;
  if (status === 401 || status === 403) return 'bad-key';
  if (status === 429) return 'quota';
  if (status === 502 || status === 503 || status === 504) return 'unavailable';
  if (obj.name === 'AbortError' || obj.name === 'TimeoutError') return 'unavailable';
  const text = `${status ?? ''} ${e instanceof Error ? e.message : String(e)}`;
  if (
    /API key not valid|API_KEY_INVALID|UNAUTHENTICATED|PERMISSION_DENIED|\b(401|403)\b/i.test(text)
  )
    return 'bad-key';
  if (/RESOURCE_EXHAUSTED|quota|rate limit|\b429\b/i.test(text)) return 'quota';
  if (/\b(502|503|504)\b|timed out|timeout|aborted/i.test(text)) return 'unavailable';
  if (
    /ENOTFOUND|ECONNREFUSED|ECONNRESET|ETIMEDOUT|EAI_AGAIN|fetch failed|network|getaddrinfo/i.test(
      text,
    )
  )
    return 'network';
  return 'other';
}

const MESSAGES: Record<ErrorKind, string> = {
  'bad-key': 'Session expired. Please sign in again.',
  quota: 'Rate limit, retry shortly.',
  unavailable: 'AiMagic service waking up or unavailable. Try again in a moment.',
  network: 'No network connection.',
  other: 'Dictation failed.',
};

export function friendlyMessage(e: unknown): string {
  if (typeof e === 'object' && e !== null && 'status' in e && e.status === 403)
    return 'Your account does not have access to this feature.';
  return MESSAGES[classifyError(e)];
}
