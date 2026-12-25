import { describe, expect, it } from 'vitest';
import { clientStorageScope } from '../src/scope.js';

const base = {
  baseUrl: 'https://api.test',
  cid: 'cid',
  redirectUri: 'https://app.test/callback',
};

describe('clientStorageScope', () => {
  it('keeps the historical clientId.cid key format for explicit clients', () => {
    expect(clientStorageScope({ ...base, clientId: 'client' })).toBe('client.cid');
  });

  it('percent-encodes both halves of an explicit scope', () => {
    expect(
      clientStorageScope({ ...base, clientId: 'my client', cid: 'a/b:c' }),
    ).toBe('my%20client.a%2Fb%3Ac');
  });

  it('derives a dynamic scope from baseUrl, cid, and redirectUri when clientId is absent', () => {
    expect(clientStorageScope(base)).toBe(
      [
        'dynamic',
        encodeURIComponent('https://api.test'),
        encodeURIComponent('cid'),
        encodeURIComponent('https://app.test/callback'),
      ].join(':'),
    );
  });

  it('is stable for equal inputs and distinct when any dynamic input differs', () => {
    const scope = clientStorageScope(base);

    expect(clientStorageScope({ ...base })).toBe(scope);
    expect(clientStorageScope({ ...base, baseUrl: 'https://other.test' })).not.toBe(scope);
    expect(clientStorageScope({ ...base, cid: 'other' })).not.toBe(scope);
    expect(clientStorageScope({ ...base, redirectUri: 'https://app.test/other' })).not.toBe(scope);
  });

  it('keeps explicit and dynamic scopes in separate namespaces', () => {
    expect(clientStorageScope({ ...base, clientId: 'client' })).not.toBe(
      clientStorageScope({ ...base, clientId: undefined }),
    );
  });
});
