import { SlotSyncError } from './errors.js';
import type { SlotRead } from './http.js';
import type { IntegrityResult } from './types.js';

export async function sha256Hex(value: Uint8Array): Promise<string> {
  if (!globalThis.crypto?.subtle) {
    throw new SlotSyncError('WebCrypto SHA-256 is unavailable in this browser.', {
      code: 'unsupported_environment',
    });
  }
  const bytes = new ArrayBuffer(value.byteLength);
  new Uint8Array(bytes).set(value);
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  return [...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, '0')).join('');
}

function expectedDigest(value?: string): string | undefined {
  if (value === undefined) return undefined;
  if (!/^[a-f0-9]{64}$/i.test(value)) {
    throw new SlotSyncError('expectedSha256 must be a 64-character SHA-256 hex digest.', {
      code: 'invalid_options',
    });
  }
  return value.toLowerCase();
}

/** Verify bytes against both server metadata and an optional known-good digest. */
export async function verifySlotRead(
  sid: string,
  read: SlotRead,
  expectedSha256?: string,
): Promise<IntegrityResult> {
  if (!read || read.notModified) {
    throw new SlotSyncError('A current slot value is required for integrity verification.', {
      code: 'integrity_unavailable',
    });
  }
  const expected = expectedDigest(expectedSha256);
  const actual = await sha256Hex(read.value);
  const serverMatches = read.sha256?.toLowerCase() === actual;
  return {
    sid,
    version: read.version.version,
    incarnation: read.version.incarnation,
    sha256: actual,
    expectedSha256: expected,
    verified: serverMatches && (expected === undefined || expected === actual),
  };
}
