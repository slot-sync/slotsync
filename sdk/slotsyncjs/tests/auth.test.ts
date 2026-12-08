import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthOptions } from '../src/auth.js';
import { AuthManager } from '../src/auth.js';
import type { SlotCache } from '../src/cache.js';
import { EventBus } from '../src/events.js';
import { mergePolicy } from '../src/policy-config.js';

function memoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    getItem: (key: string) => map.get(key) ?? null,
    setItem: (key: string, value: string) => {
      map.set(key, String(value));
    },
    removeItem: (key: string) => {
      map.delete(key);
    },
    clear: () => map.clear(),
    key: (index: number) => [...map.keys()][index] ?? null,
    get length() {
      return map.size;
    },
  } as Storage;
}

function installWindow(href = 'https://app.test/app') {
  const calls: string[] = [];
  const localStorage = memoryStorage();
  const sessionStorage = memoryStorage();

  vi.stubGlobal('window', {
    location: {
      origin: 'https://app.test',
      href,
      assign: (url: string) => {
        calls.push(url);
      },
      replace: (url: string) => {
        calls.push(url);
      },
    },
    history: { state: null, replaceState: vi.fn() },
    localStorage,
    sessionStorage,
  });

  return { calls, localStorage, sessionStorage };
}

function makeAuth(overrides: Partial<AuthOptions> = {}): AuthManager {
  const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
  return new AuthManager({
    baseUrl: 'https://api.test',
    clientId: 'client',
    redirectUri: 'https://app.test/cb',
    cid: 'cid',
    policy: mergePolicy(),
    cache,
    events: new EventBus(),
    ...overrides,
  });
}

beforeEach(() => {
  installWindow();
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('AuthManager', () => {
  it('reports injected tokens as authenticated and rejects PKCE login', async () => {
    const auth = makeAuth({
      injected: { accessToken: 'token', expiresAt: Date.now() + 3_600_000 },
    });

    expect(auth.status).toBe('authenticated');
    await expect(auth.login()).rejects.toMatchObject({ code: 'injected_tokens' });
  });

  it('reports an expired injected token', () => {
    const auth = makeAuth({
      injected: { accessToken: 'token', expiresAt: Date.now() - 1_000 },
    });

    expect(auth.status).toBe('expired');
  });

  it('builds an authorize URL with S256, state, scope, and policy', async () => {
    const { calls, sessionStorage } = installWindow();
    const auth = makeAuth();

    await auth.login();

    expect(calls).toHaveLength(1);
    const url = new URL(calls[0] as string);
    expect(url.pathname).toBe('/oauth2/authorize');
    expect(url.searchParams.get('response_type')).toBe('code');
    expect(url.searchParams.get('client_id')).toBe('client');
    expect(url.searchParams.get('redirect_uri')).toBe('https://app.test/cb');
    expect(url.searchParams.get('code_challenge_method')).toBe('S256');
    expect(url.searchParams.get('state')).toBeTruthy();
    expect(url.searchParams.get('scope')).toBe('client:cid:read client:cid:write');
    expect(url.searchParams.get('policy')).toBeTruthy();
    expect(sessionStorage.getItem('slotsync.pkce.client.cid')).toContain('verifier');
  });

  it('clears local tokens and revokes both tokens on logout', async () => {
    const { localStorage } = installWindow();
    localStorage.setItem(
      'slotsync.token.client.cid',
      JSON.stringify({ accessToken: 'access', refreshToken: 'refresh' }),
    );
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth();
    expect(auth.status).toBe('authenticated');
    await auth.logout();

    expect(auth.status).toBe('anonymous');
    expect(localStorage.getItem('slotsync.token.client.cid')).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });
});
