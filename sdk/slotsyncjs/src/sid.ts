import { SlotSyncError } from './errors.js';

export const SID_MAX_LENGTH = 128;
export const SID_PATTERN = /^[A-Za-z0-9._-]{1,128}$/;

export function isSid(value: unknown): value is string {
  return typeof value === 'string' && SID_PATTERN.test(value);
}

/** Validate before any network request so malformed ids cannot be persisted as usable state. */
export function assertSid(sid: string): void {
  if (isSid(sid)) return;
  const printable = typeof sid === 'string' ? JSON.stringify(sid) : String(sid);
  throw new SlotSyncError(
    `Invalid sid ${printable}: expected 1-128 characters matching [A-Za-z0-9._-]; ` +
      'slashes, whitespace, %, ?, #, and control characters are not allowed.',
    { code: 'invalid_sid' },
  );
}
