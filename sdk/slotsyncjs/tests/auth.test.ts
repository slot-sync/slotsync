import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthOptions } from '../src/auth.js';
import { AuthManager } from '../src/auth.js';
import type { SlotCache } from '../src/cache.js';
import { NetworkError } from '../src/errors.js';
import { EventBus } from '../src/events.js';
import { mergePolicy } from '../src/policy-config.js';
import { clientStorageScope } from '../src/scope.js';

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

interface SharedStorage {
  localStorage?: Storage;
  sessionStorage?: Storage;
}

function installWindow(href = 'https://app.test/app', shared: SharedStorage = {}) {
  const calls: string[] = [];
  const localStorage = shared.localStorage ?? memoryStorage();
  const sessionStorage = shared.sessionStorage ?? memoryStorage();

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

function storageScope(
  clientId: string | undefined,
  cid = 'cid',
  redirectUri = 'https://app.test/cb',
): string {
  return clientStorageScope({ baseUrl: 'https://api.test', clientId, cid, redirectUri });
}

function registrationResponse(clientId: string, cid = 'cid'): Response {
  return new Response(
    JSON.stringify({
      client_id: clientId,
      client_id_issued_at: 1_700_000_000,
      redirect_uris: ['https://app.test/cb'],
      grant_types: ['authorization_code', 'refresh_token'],
      response_types: ['code'],
      token_endpoint_auth_method: 'none',
      client_name: clientId,
      scope: `client:${cid}:read client:${cid}:write`,
    }),
    { status: 201, headers: { 'Content-Type': 'application/json' } },
  );
}

function tokenResponse(accessToken: string, refreshToken?: string): Response {
  return new Response(
    JSON.stringify({
      access_token: accessToken,
      refresh_token: refreshToken,
      token_type: 'Bearer',
      expires_in: 3600,
      scope: 'client:cid:read client:cid:write',
    }),
    { status: 200, headers: { 'Content-Type': 'application/json' } },
  );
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

  it('logout clears all cache partitions for the scope instead of only this tab', async () => {
    const { localStorage } = installWindow();
    localStorage.setItem(
      'slotsync.token.client.cid',
      JSON.stringify({ accessToken: 'access', refreshToken: 'refresh' }),
    );
    const cache = {
      clear: vi.fn(async () => undefined),
      clearScope: vi.fn(async () => undefined),
    };
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 200 })));
    const auth = makeAuth({ cache: cache as unknown as SlotCache });

    await auth.logout();

    expect(cache.clearScope).toHaveBeenCalledOnce();
    expect(cache.clear).not.toHaveBeenCalled();
  });

  it('a server-rejected refresh clears the cache and tokens before auth-expired', async () => {
    const { localStorage } = installWindow();
    localStorage.setItem(
      'slotsync.token.client.cid',
      JSON.stringify({ accessToken: 'access', refreshToken: 'refresh' }),
    );
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response(
          JSON.stringify({ error: 'invalid_grant', error_description: 'revoked refresh token' }),
          { status: 400, headers: { 'Content-Type': 'application/json' } },
        ),
      ),
    );
    const events = new EventBus();
    const expired = vi.fn();
    events.on('auth-expired', expired);
    const cache = {
      clear: vi.fn(async () => undefined),
      clearScope: vi.fn(async () => undefined),
    };
    const auth = makeAuth({ cache: cache as unknown as SlotCache, events });

    expect(await auth.refreshAccessToken()).toBe(false);

    expect(cache.clearScope).toHaveBeenCalledOnce();
    expect(cache.clear).not.toHaveBeenCalled();
    expect(auth.status).toBe('anonymous');
    expect(localStorage.getItem('slotsync.token.client.cid')).toBeNull();
    expect(expired).toHaveBeenCalledOnce();
  });

  it('a network failure while refreshing keeps tokens and cached values', async () => {
    const { localStorage } = installWindow();
    localStorage.setItem(
      'slotsync.token.client.cid',
      JSON.stringify({ accessToken: 'access', refreshToken: 'refresh' }),
    );
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('offline')));
    const events = new EventBus();
    const expired = vi.fn();
    events.on('auth-expired', expired);
    const cache = {
      clear: vi.fn(async () => undefined),
      clearScope: vi.fn(async () => undefined),
    };
    const auth = makeAuth({ cache: cache as unknown as SlotCache, events });

    await expect(auth.refreshAccessToken()).rejects.toBeInstanceOf(NetworkError);

    expect(cache.clearScope).not.toHaveBeenCalled();
    expect(cache.clear).not.toHaveBeenCalled();
    expect(auth.status).toBe('authenticated');
    expect(expired).not.toHaveBeenCalled();
    expect(localStorage.getItem('slotsync.token.client.cid')).toContain('refresh');
  });

  it('a transient refresh error is not treated as a rejected session', async () => {
    installWindow().localStorage.setItem(
      'slotsync.token.client.cid',
      JSON.stringify({ accessToken: 'access', refreshToken: 'refresh' }),
    );
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(new Response('busy', { status: 503, statusText: 'Unavailable' })),
    );
    const events = new EventBus();
    const expired = vi.fn();
    events.on('auth-expired', expired);
    const cache = {
      clear: vi.fn(async () => undefined),
      clearScope: vi.fn(async () => undefined),
    };
    const auth = makeAuth({ cache: cache as unknown as SlotCache, events });

    await expect(auth.refreshAccessToken()).rejects.toMatchObject({ status: 503 });

    expect(cache.clearScope).not.toHaveBeenCalled();
    expect(auth.status).toBe('authenticated');
    expect(expired).not.toHaveBeenCalled();
  });

  it('injected mode never clears its host-managed cache', async () => {
    const cache = {
      clear: vi.fn(async () => undefined),
      clearScope: vi.fn(async () => undefined),
    };
    const auth = makeAuth({
      cache: cache as unknown as SlotCache,
      injected: { accessToken: 'token', expiresAt: Date.now() - 1_000 },
    });

    expect(await auth.refreshAccessToken()).toBe(false);
    await expect(auth.logout()).rejects.toMatchObject({ code: 'injected_tokens' });
    expect(cache.clearScope).not.toHaveBeenCalled();
    expect(cache.clear).not.toHaveBeenCalled();
  });

  it('uses an explicit clientId verbatim without calling the registration endpoint', async () => {
    const { calls, localStorage } = installWindow();
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: 'pre-registered-id', cid: 'cid' });
    await auth.login();

    expect(fetchMock).not.toHaveBeenCalled();
    expect(calls).toHaveLength(1);
    const url = new URL(calls[0] as string);
    expect(url.searchParams.get('client_id')).toBe('pre-registered-id');
    expect(
      [...Array(localStorage.length).keys()].some((index) =>
        (localStorage.key(index) ?? '').startsWith('slotsync.registration.'),
      ),
    ).toBe(false);
  });
});

describe('AuthManager dynamic client registration', () => {
  it('registers a public client with the redirect URI and cid scope template', async () => {
    const { calls, localStorage, sessionStorage } = installWindow();
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-client-1'));
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: undefined });
    await auth.login();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [registrationUrl, registrationInit] = fetchMock.mock.calls[0] as [
      string,
      RequestInit,
    ];
    expect(registrationUrl).toBe('https://api.test/oauth2/register');
    expect(registrationInit.method).toBe('POST');
    expect((registrationInit.headers as Record<string, string>)['Content-Type']).toBe(
      'application/json',
    );
    expect(JSON.parse(String(registrationInit.body))).toEqual({
      redirect_uris: ['https://app.test/cb'],
      scope: 'client:cid:read client:cid:write',
      token_endpoint_auth_method: 'none',
      grant_types: ['authorization_code', 'refresh_token'],
      response_types: ['code'],
    });

    const authorizeUrl = new URL(calls[0] as string);
    expect(authorizeUrl.pathname).toBe('/oauth2/authorize');
    expect(authorizeUrl.searchParams.get('client_id')).toBe('dyn-client-1');
    expect(authorizeUrl.searchParams.get('scope')).toBe('client:cid:read client:cid:write');

    const scope = storageScope(undefined);
    const stored = JSON.parse(
      localStorage.getItem(`slotsync.registration.${scope}`) ?? 'null',
    ) as { clientId?: string; redirectUri?: string; scope?: string };
    expect(stored).toMatchObject({
      clientId: 'dyn-client-1',
      redirectUri: 'https://app.test/cb',
      scope: 'client:cid:read client:cid:write',
    });
    expect(sessionStorage.getItem(`slotsync.pkce.${scope}`)).toContain('verifier');
  });

  it('reuses the persisted registration on later starts without re-registering', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-persisted'));
    vi.stubGlobal('fetch', fetchMock);

    installWindow('https://app.test/app', shared);
    const first = makeAuth({ clientId: undefined });
    await first.login();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    const secondWindow = installWindow('https://app.test/app', shared);
    const second = makeAuth({ clientId: undefined });
    await second.login();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(secondWindow.calls).toHaveLength(1);
    const authorizeUrl = new URL(secondWindow.calls[0] as string);
    expect(authorizeUrl.searchParams.get('client_id')).toBe('dyn-persisted');
  });

  it('isolates registrations by cid and redirectUri', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    let nextId = 0;
    const fetchMock = vi.fn(async () => registrationResponse(`dyn-${++nextId}`));
    vi.stubGlobal('fetch', fetchMock);

    const { calls } = installWindow('https://app.test/app', shared);
    const appA = makeAuth({
      clientId: undefined,
      cid: 'app-a',
      redirectUri: 'https://app.test/cb-a',
    });
    const appB = makeAuth({
      clientId: undefined,
      cid: 'app-b',
      redirectUri: 'https://app.test/cb-b',
    });
    const appASecondCallback = makeAuth({
      clientId: undefined,
      cid: 'app-a',
      redirectUri: 'https://app.test/cb-a2',
    });

    await appA.login();
    await appB.login();
    await appASecondCallback.login();

    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(calls.map((value) => new URL(value).searchParams.get('client_id'))).toEqual([
      'dyn-1',
      'dyn-2',
      'dyn-3',
    ]);
    const scopeA = storageScope(undefined, 'app-a', 'https://app.test/cb-a');
    const scopeB = storageScope(undefined, 'app-b', 'https://app.test/cb-b');
    const scopeA2 = storageScope(undefined, 'app-a', 'https://app.test/cb-a2');
    expect(scopeA).not.toBe(scopeB);
    expect(scopeA).not.toBe(scopeA2);
    expect(shared.localStorage.key(0)).not.toBe(shared.localStorage.key(1));
    for (const scope of [scopeA, scopeB, scopeA2]) {
      expect(shared.localStorage.getItem(`slotsync.registration.${scope}`)).not.toBeNull();
    }

    const againWindow = installWindow('https://app.test/app', shared);
    await appA.login();
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(new URL(againWindow.calls[0] as string).searchParams.get('client_id')).toBe(
      'dyn-1',
    );
  });

  it('coalesces concurrent login registrations into one request', async () => {
    const { calls } = installWindow();
    const fetchMock = vi.fn(async () => {
      await new Promise((resolve) => setTimeout(resolve, 10));
      return registrationResponse('dyn-once');
    });
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: undefined });
    await Promise.all([auth.login(), auth.login()]);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(calls).toHaveLength(2);
    for (const call of calls) {
      expect(new URL(call).searchParams.get('client_id')).toBe('dyn-once');
    }
  });

  it('surfaces registration errors, persists nothing, and retries on the next login', async () => {
    const { calls, localStorage } = installWindow();
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            error: 'invalid_redirect_uri',
            error_description: 'redirect_uri must use https (http is only allowed for loopback)',
          }),
          { status: 400, headers: { 'Content-Type': 'application/json' } },
        ),
      )
      .mockResolvedValueOnce(registrationResponse('dyn-retry'));
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: undefined });
    await expect(auth.login()).rejects.toMatchObject({
      code: 'invalid_redirect_uri',
      status: 400,
      message: 'redirect_uri must use https (http is only allowed for loopback)',
    });
    expect(calls).toHaveLength(0);
    expect(localStorage.getItem(`slotsync.registration.${storageScope(undefined)}`)).toBeNull();

    await auth.login();
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(new URL(calls[0] as string).searchParams.get('client_id')).toBe('dyn-retry');
  });

  it('rejects a registration response without a client_id', async () => {
    installWindow();
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ scope: 'client:cid:read' }), {
        status: 201,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: undefined });
    await expect(auth.login()).rejects.toMatchObject({ code: 'invalid_response' });
  });

  it('exchanges the callback code with the persisted dynamic client id', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-callback'));
    vi.stubGlobal('fetch', fetchMock);

    const startWindow = installWindow('https://app.test/app', shared);
    const first = makeAuth({ clientId: undefined });
    await first.login();
    const authorizeUrl = new URL(startWindow.calls[0] as string);
    const state = authorizeUrl.searchParams.get('state');
    expect(state).toBeTruthy();

    const tokenFetch = vi.fn().mockResolvedValue(tokenResponse('access-1', 'refresh-1'));
    vi.stubGlobal('fetch', tokenFetch);
    const callbackWindow = installWindow(
      `https://app.test/cb?code=auth-code&state=${encodeURIComponent(state as string)}`,
      shared,
    );
    const second = makeAuth({ clientId: undefined });
    await second.login();

    expect(tokenFetch).toHaveBeenCalledTimes(1);
    const [tokenUrl, tokenInit] = tokenFetch.mock.calls[0] as [string, RequestInit];
    expect(tokenUrl).toBe('https://api.test/oauth2/token');
    const body = tokenInit.body as URLSearchParams;
    expect(body.get('grant_type')).toBe('authorization_code');
    expect(body.get('code')).toBe('auth-code');
    expect(body.get('client_id')).toBe('dyn-callback');
    expect(body.get('redirect_uri')).toBe('https://app.test/cb');
    expect(body.get('code_verifier')).toBeTruthy();

    expect(second.status).toBe('authenticated');
    expect(shared.localStorage.getItem(`slotsync.token.${storageScope(undefined)}`)).toContain(
      'access-1',
    );
    expect(callbackWindow.calls).toContain('https://app.test/app');
  });

  it('reports a missing registration on callback and allows a fresh login', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-old'));
    vi.stubGlobal('fetch', fetchMock);

    const startWindow = installWindow('https://app.test/app', shared);
    const first = makeAuth({ clientId: undefined });
    await first.login();
    const state = new URL(startWindow.calls[0] as string).searchParams.get('state');
    const scope = storageScope(undefined);
    shared.localStorage.removeItem(`slotsync.registration.${scope}`);

    const callbackFetch = vi.fn();
    vi.stubGlobal('fetch', callbackFetch);
    installWindow(
      `https://app.test/cb?code=auth-code&state=${encodeURIComponent(state as string)}`,
      shared,
    );
    const second = makeAuth({ clientId: undefined });

    await expect(second.ready).rejects.toMatchObject({ code: 'registration_missing' });
    expect(callbackFetch).not.toHaveBeenCalled();
    expect(shared.sessionStorage.getItem(`slotsync.pkce.${scope}`)).toBeNull();

    const reloginFetch = vi.fn().mockResolvedValue(registrationResponse('dyn-new'));
    vi.stubGlobal('fetch', reloginFetch);
    const reloginWindow = installWindow('https://app.test/app', shared);
    const third = makeAuth({ clientId: undefined });
    await third.login();

    expect(reloginFetch).toHaveBeenCalledTimes(1);
    expect(new URL(reloginWindow.calls[0] as string).searchParams.get('client_id')).toBe(
      'dyn-new',
    );
  });

  it('refreshes tokens with the persisted dynamic client id', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const scope = storageScope(undefined);
    shared.localStorage.setItem(
      `slotsync.token.${scope}`,
      JSON.stringify({
        accessToken: 'expired-access',
        refreshToken: 'refresh-1',
        expiresAt: Date.now() - 1_000,
      }),
    );
    shared.localStorage.setItem(
      `slotsync.registration.${scope}`,
      JSON.stringify({
        clientId: 'dyn-refresh',
        redirectUri: 'https://app.test/cb',
        scope: 'client:cid:read client:cid:write',
        registeredAt: 1,
      }),
    );
    installWindow('https://app.test/app', shared);
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('access-2', 'refresh-2'));
    vi.stubGlobal('fetch', fetchMock);

    const auth = makeAuth({ clientId: undefined });
    expect(auth.status).toBe('expired');
    expect(await auth.getAccessToken()).toBe('access-2');

    const [, tokenInit] = fetchMock.mock.calls[0] as [string, RequestInit];
    const body = tokenInit.body as URLSearchParams;
    expect(body.get('grant_type')).toBe('refresh_token');
    expect(body.get('client_id')).toBe('dyn-refresh');
    expect(auth.status).toBe('authenticated');
  });
});
