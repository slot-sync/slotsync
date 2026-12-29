import { afterEach, describe, expect, it, vi } from 'vitest';
import { HttpClient } from '../src/http.js';
import { sha256Hex, verifySlotRead } from '../src/integrity.js';
import { clientStorageScope } from '../src/scope.js';

const HELLO_SHA256 = '2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824';

function client(): HttpClient {
  return new HttpClient({
    baseUrl: 'https://gw.example',
    cid: 'team',
    owner: 'owner/a',
    getAccessToken: async () => 'token',
    refreshAccessToken: async () => false,
    isInjected: true,
  });
}

afterEach(() => vi.unstubAllGlobals());

describe('sharing API', () => {
  it('adds the owner discriminator and reads version-bound digest headers', async () => {
    const bytes = new TextEncoder().encode('hello');
    const calls: RequestInit[] = [];
    vi.stubGlobal('fetch', async (_url: string, init: RequestInit) => {
      calls.push(init);
      return new Response(bytes, {
        status: 200,
        headers: { ETag: '"3:7"', 'X-Slot-SHA256': HELLO_SHA256, 'X-Actor': 'writer' },
      });
    });
    const read = await client().getSlot('a');
    expect(read).toMatchObject({ sha256: HELLO_SHA256, actor: 'writer' });
    expect(new Headers(calls[0].headers).get('X-SlotSync-Owner')).toBe('owner/a');
    await expect(verifySlotRead('a', read, HELLO_SHA256)).resolves.toMatchObject({ verified: true });
  });

  it('uses the bearer sharing endpoints and maps SDK field names to the wire format', async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      calls.push({ url, init });
      return new Response(JSON.stringify({ id: 'share-1' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    await client().grantShare({ email: 'b@example.com', clientId: 'tv', sidPrefix: 'pub/', write: true });
    expect(calls[0].url).toBe('https://gw.example/dp/v1/clients/team/shares');
    expect(JSON.parse(String(calls[0].init.body))).toMatchObject({
      email: 'b@example.com', client_id: 'tv', sid_prefix: 'pub/', write: true,
    });
  });

  it('fetches integrity metadata for a specific version', async () => {
    const urls: string[] = [];
    vi.stubGlobal('fetch', async (url: string) => {
      urls.push(url);
      return new Response(JSON.stringify({ algorithm: 'sha-256', sha256: HELLO_SHA256 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
    await client().getIntegrity('a/b', 7);
    expect(urls[0]).toBe('https://gw.example/dp/v1/clients/team/slots/a%2Fb/integrity?version=7');
  });
});

describe('integrity verification', () => {
  it('detects a modified value even when the expected digest is the original', async () => {
    const read = {
      notModified: false as const,
      value: new TextEncoder().encode('tampered'),
      version: { incarnation: 3, version: 7 },
      sha256: HELLO_SHA256,
    };
    await expect(verifySlotRead('a', read, HELLO_SHA256)).resolves.toMatchObject({ verified: false });
  });

  it('computes the standard SHA-256 hex digest', async () => {
    await expect(sha256Hex(new TextEncoder().encode('hello'))).resolves.toBe(HELLO_SHA256);
  });
});

describe('shared cache isolation', () => {
  it('includes owner in the storage scope without changing legacy keys', () => {
    const base = { baseUrl: 'https://gw', clientId: 'app', cid: 'team', redirectUri: 'https://app/cb' };
    expect(clientStorageScope(base)).toBe('app.team');
    expect(clientStorageScope({ ...base, owner: 'owner/a' })).toBe('app.team.owner%2Fa');
  });
});
