import { describe, expect, it } from 'vitest';
import { base64UrlToBytes, bytesToBase64Url } from '../src/lib/webauthn.js';

describe('passkey base64url helpers', () => {
  it('round-trips bytes without adding base64url padding', () => {
    const bytes = new Uint8Array([0, 1, 250, 251, 252, 253, 254, 255]);
    const encoded = bytesToBase64Url(bytes);
    expect(encoded).not.toMatch(/[+/=]/);
    expect(encoded).toBe('AAH6-_z9_v8');
    expect(base64UrlToBytes(encoded)).toEqual(bytes);
  });

  it('accepts padded and plain base64 inputs', () => {
    expect(base64UrlToBytes('AA==')).toEqual(new Uint8Array([0]));
    expect(base64UrlToBytes('AA')).toEqual(new Uint8Array([0]));
    expect(base64UrlToBytes('AQID')).toEqual(new Uint8Array([1, 2, 3]));
  });
});
