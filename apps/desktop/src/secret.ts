import { safeStorage } from 'electron';
import type { GatewaySessionConfig } from './gateway-session';
import { existsSync, readFileSync, rmSync, writeFileSync } from 'node:fs';

export type { GatewaySessionConfig };

function normalizeGatewaySession(raw: unknown): GatewaySessionConfig | null {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) return null;
  const r = raw as Record<string, unknown>;
  if (
    typeof r.baseUrl !== 'string' ||
    typeof r.installationId !== 'string' ||
    typeof r.accessToken !== 'string'
  ) {
    return null;
  }
  const baseUrl = r.baseUrl.trim().replace(/\/+$/, '');
  const installationId = r.installationId.trim();
  const accessToken = r.accessToken.trim();
  if (!baseUrl || !installationId || !accessToken) return null;
  let parsed: URL;
  try {
    parsed = new URL(baseUrl);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
  const cleanUrl = `${parsed.origin}${parsed.pathname.replace(/\/+$/, '')}`;
  const email = typeof r.email === 'string' && r.email.trim() ? r.email.trim() : undefined;
  const refreshToken =
    typeof r.refreshToken === 'string' && r.refreshToken.trim()
      ? r.refreshToken.trim()
      : undefined;
  const exp = typeof r.accessExpiresAt === 'number' && Number.isFinite(r.accessExpiresAt);
  return {
    baseUrl: cleanUrl,
    ...(email ? { email } : {}),
    installationId,
    accessToken,
    ...(refreshToken ? { refreshToken } : {}),
    ...(exp ? { accessExpiresAt: r.accessExpiresAt as number } : {}),
  };
}

/**
 * Gateway session credentials at rest, encrypted with the OS keychain via safeStorage.
 * Never falls back to plaintext storage or environment variables.
 */
export class GatewayVault {
  constructor(private readonly file: string) {}

  get available(): boolean {
    return safeStorage.isEncryptionAvailable();
  }

  get(): GatewaySessionConfig | null {
    if (!existsSync(this.file) || !this.available) return null;
    try {
      const json = safeStorage.decryptString(readFileSync(this.file));
      return normalizeGatewaySession(JSON.parse(json));
    } catch {
      return null;
    }
  }

  has(): boolean {
    return this.get() !== null;
  }

  set(session: GatewaySessionConfig): void {
    if (!this.available) throw new Error('Secure storage is not available on this system.');
    const clean = normalizeGatewaySession(session);
    if (!clean) throw new Error('Invalid gateway session configuration.');
    writeFileSync(this.file, safeStorage.encryptString(JSON.stringify(clean)));
  }

  clear(): void {
    rmSync(this.file, { force: true });
  }
}
