import { describe, expect, it } from 'vitest';
import { hasOAuthCallback, shouldAutoConnect } from '../src/lib/slots-connect.js';

describe('slots OAuth auto-connect', () => {
  it('detects success and error callbacks', () => {
    expect(hasOAuthCallback('?code=abc&state=xyz')).toBe(true);
    expect(hasOAuthCallback('?error=access_denied')).toBe(true);
    expect(hasOAuthCallback('?tab=slots')).toBe(false);
  });

  it('resumes the pending connection after the callback reload', () => {
    expect(shouldAutoConnect('cid-1', 'cid-1', '?tab=slots')).toBe(true);
    expect(shouldAutoConnect('cid-2', 'cid-1', '?tab=slots')).toBe(false);
    expect(shouldAutoConnect('', 'cid-1', '?tab=slots')).toBe(false);
  });

  it('connects immediately on the callback page and ignores other pages', () => {
    expect(shouldAutoConnect('cid-1', null, '?code=abc&state=xyz')).toBe(true);
    expect(shouldAutoConnect('cid-1', null, '?tab=slots')).toBe(false);
    expect(shouldAutoConnect('cid-1', null, '?error=access_denied')).toBe(true);
  });
});
