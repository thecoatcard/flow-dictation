/** What the app does at launch, decided from the stored session. Pure, so it is easy to test. */
export type StartupOutcome = 'ready' | 'sign-in';

export interface StartupAuth {
  isSignedIn(): boolean;
  needsRefresh(): boolean;
  refresh(): Promise<string | null>;
}

/**
 * No session -> sign-in window. A session whose access token expired is refreshed first: if the server
 * revokes it the session is cleared and the user signs in again. A refresh that fails for another reason
 * (offline) keeps the session, so the app stays usable and the next AI call reports the network problem.
 */
export async function resolveStartup(auth: StartupAuth): Promise<StartupOutcome> {
  if (!auth.isSignedIn()) return 'sign-in';
  if (auth.needsRefresh()) await auth.refresh();
  return auth.isSignedIn() ? 'ready' : 'sign-in';
}

export const SIGN_IN_PROMPT = 'Sign in to continue';

/** The gate in front of every AI path. When it returns false, the caller shows the sign-in window. */
export function aiAllowed(auth: Pick<StartupAuth, 'isSignedIn'>, showSignIn: () => void): boolean {
  if (auth.isSignedIn()) return true;
  showSignIn();
  return false;
}
