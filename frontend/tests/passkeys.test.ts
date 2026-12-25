import { describe, expect, it } from 'vitest';
import { passkeysLoadKey } from '../src/lib/passkeys.js';

describe('passkey load key', () => {
  it('waits until the email is verified', () => {
    expect(passkeysLoadKey(false, 'u1')).toBe('');
  });

  it('loads once per verified user, including after verification flips', () => {
    expect(passkeysLoadKey(true, 'u1')).toBe('u1');
    expect(passkeysLoadKey(true, 'u2')).toBe('u2');
  });
});
