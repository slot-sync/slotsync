import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthOptions } from '../src/auth.js';
import { AuthManager } from '../src/auth.js';
import type { SlotCache } from '../src/cache.js';
import { NetworkError, SlotSyncError } from '../src/errors.js';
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
  const location = {
    origin: 'https://app.test',
    href,
    assign: (url: string) => {
      calls.push(url);
    },
    replace: (url: string) => {
      calls.push(url);
      location.href = url;
    },
  };
  const history = {
    state: null,
    replaceState: vi.fn((_state: unknown, _title: string, url?: string | URL | null) => {
      if (url !== undefined && url !== null) {
        location.href = new URL(String(url), location.href).toString();
      }
    }),
  };

  vi.stubGlobal('window', {
    location,
    history,
    localStorage,
    sessionStorage,
  });

  return { calls, localStorage, sessionStorage, location, history };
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
  vi.useRealTimers();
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

function seedTokens(localStorage: Storage, scope: string, tokens: Record<string, unknown>): void {
  localStorage.setItem(`slotsync.token.${scope}`, JSON.stringify(tokens));
}

function seedPkce(
  sessionStorage: Storage,
  scope: string,
  overrides: Record<string, unknown> = {},
): void {
  sessionStorage.setItem(
    `slotsync.pkce.${scope}`,
    JSON.stringify({
      verifier: 'verifier-1',
      state: 'state-1',
      redirectUri: 'https://app.test/cb',
      returnTo: 'https://app.test/app',
      createdAt: Date.now(),
      ...overrides,
    }),
  );
}

function readJson(storage: Storage, key: string): Record<string, unknown> | null {
  const raw = storage.getItem(key);
  return raw === null ? null : (JSON.parse(raw) as Record<string, unknown>);
}

describe('AuthManager token refresh lifecycle', () => {
  it('a rejected refresh clears the session and the cache and emits auth-expired once', async () => {
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'expired-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({ error: 'invalid_grant', error_description: 'refresh token revoked' }),
        { status: 400, headers: { 'Content-Type': 'application/json' } },
      ),
    );
    vi.stubGlobal('fetch', fetchMock);
    const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
    const events = new EventBus();
    const expired: unknown[] = [];
    events.on('auth-expired', (payload) => expired.push(payload));
    const auth = makeAuth({ cache, events });
    expect(auth.status).toBe('expired');

    await expect(auth.getAccessToken()).resolves.toBeNull();

    expect(auth.status).toBe('anonymous');
    expect(localStorage.getItem(`slotsync.token.${scope}`)).toBeNull();
    expect(cache.clear).toHaveBeenCalledTimes(1);
    expect(expired).toHaveLength(1);
    expect(expired[0]).toBeInstanceOf(SlotSyncError);
    expect(expired[0]).toMatchObject({
      code: 'auth_expired',
      status: 401,
      message: 'refresh token revoked',
    });
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/oauth2/token');
    expect(init.method).toBe('POST');
    expect(init.cache).toBe('no-store');
    const body = init.body as URLSearchParams;
    expect(body.get('grant_type')).toBe('refresh_token');
    expect(body.get('refresh_token')).toBe('refresh-1');
    expect(body.get('client_id')).toBe('client');

    // A cleared session must not hit the token endpoint again or re-emit.
    await expect(auth.getAccessToken()).resolves.toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(expired).toHaveLength(1);
  });

  it('falls back to the HTTP status text when a rejected refresh has no JSON body', async () => {
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'expired-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi.fn().mockResolvedValue(
      new Response('unavailable', { status: 400, statusText: 'Bad Request' }),
    );
    vi.stubGlobal('fetch', fetchMock);
    const events = new EventBus();
    const expired: unknown[] = [];
    events.on('auth-expired', (payload) => expired.push(payload));
    const auth = makeAuth({ events });

    await expect(auth.getAccessToken()).resolves.toBeNull();

    expect(expired).toHaveLength(1);
    expect(expired[0]).toMatchObject({
      code: 'auth_expired',
      status: 401,
      message: 'Bad Request',
    });
    expect(auth.status).toBe('anonymous');
  });

  it('persists rotated tokens with a fresh expiry and uses the rotated refresh token next time', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    const key = `slotsync.token.${scope}`;
    seedTokens(localStorage, scope, {
      accessToken: 'old-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(tokenResponse('access-2', 'refresh-2'))
      .mockResolvedValueOnce(tokenResponse('access-3', 'refresh-3'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.getAccessToken()).resolves.toBe('access-2');

    expect(auth.status).toBe('authenticated');
    expect(readJson(localStorage, key)).toMatchObject({
      accessToken: 'access-2',
      refreshToken: 'refresh-2',
      expiresAt: Date.now() + 3_600_000,
      scope: 'client:cid:read client:cid:write',
    });

    // Entering the 60 s expiry skew window forces another proactive refresh.
    vi.setSystemTime(Date.now() + 3_540_000);
    expect(auth.status).toBe('expired');
    await expect(auth.getAccessToken()).resolves.toBe('access-3');

    expect(fetchMock).toHaveBeenCalledTimes(2);
    const secondBody = (fetchMock.mock.calls[1] as [string, RequestInit])[1]
      .body as URLSearchParams;
    expect(secondBody.get('refresh_token')).toBe('refresh-2');
    expect(readJson(localStorage, key)).toMatchObject({
      accessToken: 'access-3',
      refreshToken: 'refresh-3',
      expiresAt: Date.now() + 3_600_000,
    });
  });

  it('keeps the previous refresh token when the token response does not rotate it', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'old-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ access_token: 'access-2', expires_in: '3600' }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.getAccessToken()).resolves.toBe('access-2');

    const stored = readJson(localStorage, `slotsync.token.${scope}`);
    expect(stored?.accessToken).toBe('access-2');
    expect(stored?.refreshToken).toBe('refresh-1');
    expect(stored?.expiresAt).toBe(Date.now() + 3_600_000);
    expect(auth.status).toBe('authenticated');
  });

  it('coalesces concurrent refresh attempts into a single token request', async () => {
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'old-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    let release!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => {
      release = resolve;
    });
    const fetchMock = vi.fn().mockReturnValue(pending);
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    const first = auth.getAccessToken();
    const second = auth.getAccessToken();
    const direct = auth.refreshAccessToken();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    release(tokenResponse('access-2', 'refresh-2'));
    await expect(Promise.all([first, second])).resolves.toEqual(['access-2', 'access-2']);
    await expect(direct).resolves.toBe(true);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(readJson(localStorage, `slotsync.token.${scope}`)?.accessToken).toBe('access-2');
  });

  it('leaves the expired session intact when the refresh request fails at the network level', async () => {
    const { localStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'old-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('offline'))
      .mockResolvedValueOnce(tokenResponse('access-2', 'refresh-2'));
    vi.stubGlobal('fetch', fetchMock);
    const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
    const events = new EventBus();
    const expired: unknown[] = [];
    events.on('auth-expired', (payload) => expired.push(payload));
    const auth = makeAuth({ cache, events });

    await expect(auth.getAccessToken()).rejects.toBeInstanceOf(NetworkError);

    expect(auth.status).toBe('expired');
    expect(expired).toEqual([]);
    expect(cache.clear).not.toHaveBeenCalled();
    expect(readJson(localStorage, `slotsync.token.${scope}`)?.accessToken).toBe('old-access');

    // The in-flight promise was released, so a later attempt can still succeed.
    await expect(auth.getAccessToken()).resolves.toBe('access-2');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(auth.status).toBe('authenticated');
  });

  it('fails the refresh with auth-expired when the stored dynamic registration is missing', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const scope = storageScope(undefined);
    seedTokens(shared.localStorage, scope, {
      accessToken: 'expired-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    installWindow('https://app.test/app', shared);
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
    const events = new EventBus();
    const expired: unknown[] = [];
    events.on('auth-expired', (payload) => expired.push(payload));
    const auth = makeAuth({ clientId: undefined, cache, events });
    expect(auth.status).toBe('expired');

    await expect(auth.refreshAccessToken()).resolves.toBe(false);

    expect(fetchMock).not.toHaveBeenCalled();
    expect(expired).toHaveLength(1);
    expect(expired[0]).toMatchObject({
      code: 'auth_expired',
      status: 401,
      message: 'OAuth client registration is missing. Sign in again.',
    });
    expect(auth.status).toBe('anonymous');
    expect(shared.localStorage.getItem(`slotsync.token.${scope}`)).toBeNull();
    expect(cache.clear).toHaveBeenCalledTimes(1);
  });

  it('treats a token expiring within the next minute as expired, and later as valid', () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
    const { localStorage } = installWindow();

    seedTokens(localStorage, 'client.cid', {
      accessToken: 'access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() + 60_000,
    });
    expect(makeAuth().status).toBe('expired');

    seedTokens(localStorage, 'client.cid', {
      accessToken: 'access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() + 60_001,
    });
    expect(makeAuth().status).toBe('authenticated');

    // Without a refresh token an expired access token leaves nothing to renew.
    seedTokens(localStorage, 'client.cid', {
      accessToken: 'access',
      expiresAt: Date.now() - 1_000,
    });
    expect(makeAuth().status).toBe('anonymous');
  });

  it('never refreshes, revokes or logs out injected tokens', async () => {
    installWindow();
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
    const auth = makeAuth({
      cache,
      injected: {
        accessToken: 'injected-access',
        refreshToken: 'injected-refresh',
        expiresAt: Date.now() - 1_000,
      },
    });

    expect(auth.status).toBe('expired');
    await expect(auth.refreshAccessToken()).resolves.toBe(false);
    // Injected tokens are never refreshed, so the expired token is handed to the caller as-is.
    await expect(auth.getAccessToken()).resolves.toBe('injected-access');
    await expect(auth.logout()).rejects.toMatchObject({ code: 'injected_tokens' });

    expect(fetchMock).not.toHaveBeenCalled();
    expect(cache.clear).not.toHaveBeenCalled();
    expect(auth.status).toBe('expired');
  });

  it('logout clears PKCE, tokens and cache even when revoke and cache clear fail', async () => {
    const { localStorage, sessionStorage } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, { accessToken: 'access', refreshToken: 'refresh' });
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('offline'));
    vi.stubGlobal('fetch', fetchMock);
    const cache = {
      clear: vi.fn(async () => {
        throw new Error('cache unavailable');
      }),
    } as unknown as SlotCache;
    const auth = makeAuth({ cache });

    await expect(auth.logout()).resolves.toBeUndefined();

    expect(auth.status).toBe('anonymous');
    expect(localStorage.getItem(`slotsync.token.${scope}`)).toBeNull();
    expect(sessionStorage.getItem(`slotsync.pkce.${scope}`)).toBeNull();
    expect(cache.clear).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    const revocations = fetchMock.mock.calls.map(([url, init]) => {
      const body = (init as RequestInit).body as URLSearchParams;
      return [url, body.get('token'), body.get('token_type_hint')];
    });
    expect(revocations).toEqual([
      ['https://api.test/oauth2/revoke', 'access', 'access_token'],
      ['https://api.test/oauth2/revoke', 'refresh', 'refresh_token'],
    ]);

    // Logging out again without a session does not revoke anything twice.
    await auth.logout();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('login is a no-op while a stored access token is still valid', async () => {
    const { localStorage, calls } = installWindow();
    seedTokens(localStorage, 'client.cid', {
      accessToken: 'live-access',
      expiresAt: Date.now() + 3_600_000,
    });
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await auth.login();

    expect(calls).toEqual([]);
    expect(fetchMock).not.toHaveBeenCalled();
    expect(auth.status).toBe('authenticated');
  });

  it('login refreshes an expired stored session instead of redirecting', async () => {
    const { localStorage, calls } = installWindow();
    seedTokens(localStorage, 'client.cid', {
      accessToken: 'old-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('new-access', 'new-refresh'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();
    expect(auth.status).toBe('expired');

    await auth.login();

    expect(calls).toEqual([]);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(auth.status).toBe('authenticated');
    await expect(auth.getAccessToken()).resolves.toBe('new-access');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('login falls back to a fresh authorization when the stored refresh token is rejected', async () => {
    const { localStorage, calls } = installWindow();
    const scope = 'client.cid';
    seedTokens(localStorage, scope, {
      accessToken: 'expired-access',
      refreshToken: 'refresh-1',
      expiresAt: Date.now() - 1_000,
    });
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({ error: 'invalid_grant', error_description: 'refresh token rejected' }),
        { status: 400, headers: { 'Content-Type': 'application/json' } },
      ),
    );
    vi.stubGlobal('fetch', fetchMock);
    const cache = { clear: vi.fn(async () => undefined) } as unknown as SlotCache;
    const events = new EventBus();
    const expired: unknown[] = [];
    events.on('auth-expired', (payload) => expired.push(payload));
    const auth = makeAuth({ cache, events });

    await auth.login();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(calls).toHaveLength(1);
    const authorizeUrl = new URL(calls[0] as string);
    expect(authorizeUrl.pathname).toBe('/oauth2/authorize');
    expect(authorizeUrl.searchParams.get('client_id')).toBe('client');
    expect(localStorage.getItem(`slotsync.token.${scope}`)).toBeNull();
    expect(cache.clear).toHaveBeenCalledTimes(1);
    expect(expired).toHaveLength(1);
    expect(expired[0]).toMatchObject({ code: 'auth_expired', status: 401 });
    expect(auth.status).toBe('anonymous');
  });
});

describe('AuthManager callback lifecycle', () => {
  const scope = 'client.cid';
  const tokenKey = `slotsync.token.${scope}`;
  const pkceKey = `slotsync.pkce.${scope}`;
  const callbackUrl = 'https://app.test/cb?code=auth-code&state=state-1';

  it('exchanges the code with the stored verifier, persists tokens, and cleans the callback URL', async () => {
    const { localStorage, sessionStorage, calls, location, history } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('access-1', 'refresh-1'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await auth.ready;

    expect(auth.status).toBe('authenticated');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/oauth2/token');
    expect(init.method).toBe('POST');
    const body = init.body as URLSearchParams;
    expect(body.get('grant_type')).toBe('authorization_code');
    expect(body.get('code')).toBe('auth-code');
    expect(body.get('client_id')).toBe('client');
    expect(body.get('redirect_uri')).toBe('https://app.test/cb');
    expect(body.get('code_verifier')).toBe('verifier-1');

    expect(readJson(localStorage, tokenKey)).toMatchObject({
      accessToken: 'access-1',
      refreshToken: 'refresh-1',
    });
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(history.replaceState).toHaveBeenCalledTimes(1);
    expect(history.replaceState.mock.calls[0][2]).toBe('/cb');
    expect(calls).toEqual(['https://app.test/app']);
    expect(location.href).toBe('https://app.test/app');

    // A second login on the cleaned URL with a valid token must not redirect again.
    await auth.login();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(calls).toEqual(['https://app.test/app']);
  });

  it('restores the stored returnTo hash without replacing the page', async () => {
    const { sessionStorage, location, calls, history } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope, { returnTo: 'https://app.test/cb#done' });
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('access-1', 'refresh-1'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await auth.ready;

    expect(auth.status).toBe('authenticated');
    expect(calls).toEqual([]);
    expect(location.href).toBe('https://app.test/cb#done');
    // First call removes the callback query, the second re-applies the hash.
    expect(history.replaceState).toHaveBeenCalledTimes(2);
    expect(history.replaceState.mock.calls[1][2]).toBe('/cb#done');
  });

  it('a denial error is rethrown once from login and later login starts a fresh authorization', async () => {
    const url =
      'https://app.test/cb?error=access_denied&error_description=User%20denied&state=state-1&scope=x';
    const { sessionStorage, location, calls } = installWindow(url);
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'access_denied',
      status: 400,
      message: 'User denied',
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(location.href).toBe('https://app.test/cb');
    expect(auth.status).toBe('anonymous');

    await expect(auth.login()).rejects.toMatchObject({ code: 'access_denied', status: 400 });
    expect(calls).toEqual([]);

    // The remembered callback error was consumed by the call above; this time a new
    // authorize redirect is issued.
    await auth.login().catch(() => undefined);
    expect(calls).toHaveLength(1);
    const authorizeUrl = new URL(calls[0] as string);
    expect(authorizeUrl.pathname).toBe('/oauth2/authorize');
    expect(authorizeUrl.searchParams.get('client_id')).toBe('client');
  });

  it('an OAuth error without a description falls back to the error code as the message', async () => {
    const { location } = installWindow('https://app.test/cb?error=access_denied&state=state-1');
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'access_denied',
      status: 400,
      message: 'access_denied',
    });
    expect(location.href).toBe('https://app.test/cb');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('rejects a callback with no stored PKCE entry, clears the params, and does not exchange', async () => {
    const { location, sessionStorage } = installWindow(callbackUrl);
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'invalid_state',
      message: 'No PKCE state found for this callback.',
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(location.href).toBe('https://app.test/cb');
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(auth.status).toBe('anonymous');
  });

  it('rejects an expired PKCE authorization, removes it, and clears the params', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
    const { location, sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope, { createdAt: Date.now() - 15 * 60_000 - 1 });
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'expired_state',
      message: 'The PKCE authorization attempt has expired. Try again.',
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(location.href).toBe('https://app.test/cb');
  });

  it('accepts a PKCE authorization that is exactly at the TTL boundary', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00Z'));
    const { sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope, { createdAt: Date.now() - 15 * 60_000 });
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('access-1', 'refresh-1'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await auth.ready;

    expect(auth.status).toBe('authenticated');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
  });

  it('rejects a mismatched state, removes the PKCE entry, and never calls the token endpoint', async () => {
    const { location, sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope, { state: 'expected-state' });
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'invalid_state',
      message: 'OAuth state does not match the pending authorization.',
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(location.href).toBe('https://app.test/cb');
    expect(auth.status).toBe('anonymous');
  });

  it('surfaces a token endpoint OAuth error and removes the unexchangeable PKCE entry', async () => {
    const { location, sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({ error: 'invalid_grant', error_description: 'authorization code expired' }),
        { status: 400, headers: { 'Content-Type': 'application/json' } },
      ),
    );
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'invalid_grant',
      status: 400,
      message: 'authorization code expired',
    });
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(location.href).toBe('https://app.test/cb');
    expect(auth.status).toBe('anonymous');
  });

  it('rejects a token response without access_token and removes the PKCE entry', async () => {
    const { location, sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ token_type: 'Bearer', expires_in: 3600 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'invalid_response',
      message: 'Token endpoint returned no access_token.',
    });
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
    expect(location.href).toBe('https://app.test/cb');
    expect(auth.status).toBe('anonymous');
  });

  it('rethrows a network failure from the token endpoint after clearing the callback params', async () => {
    const { location, sessionStorage } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope);
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('offline'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).rejects.toMatchObject({
      code: 'network_error',
      message: 'OAuth token request failed.',
    });
    expect(location.href).toBe('https://app.test/cb');
    expect(auth.status).toBe('anonymous');
    // The pending PKCE entry was not discarded by the transport failure.
    expect(sessionStorage.getItem(pkceKey)).not.toBeNull();
  });

  it('still authenticates in memory when token persistence throws', async () => {
    const { localStorage, sessionStorage, location } = installWindow(callbackUrl);
    seedPkce(sessionStorage, scope);
    localStorage.setItem = () => {
      throw new Error('quota exceeded');
    };
    const fetchMock = vi.fn().mockResolvedValue(tokenResponse('access-1', 'refresh-1'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await auth.ready;

    expect(auth.status).toBe('authenticated');
    await expect(auth.getAccessToken()).resolves.toBe('access-1');
    expect(location.href).toBe('https://app.test/app');
    expect(sessionStorage.getItem(pkceKey)).toBeNull();
  });

  it('ignores a callback that has a code but no state', async () => {
    const { location } = installWindow('https://app.test/cb?code=only-code');
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.ready).resolves.toBeUndefined();
    await expect(auth.login()).resolves.toBeUndefined();

    expect(fetchMock).not.toHaveBeenCalled();
    expect(auth.status).toBe('anonymous');
    expect(location.href).toBe('https://app.test/cb?code=only-code');
  });
});

describe('AuthManager storage validation', () => {
  it('ignores a stored registration for a different redirect URI and registers anew', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const scope = storageScope(undefined);
    shared.localStorage.setItem(
      `slotsync.registration.${scope}`,
      JSON.stringify({
        clientId: 'stale-client',
        redirectUri: 'https://app.test/other',
        scope: 'client:cid:read client:cid:write',
        registeredAt: 1,
      }),
    );
    installWindow('https://app.test/app', shared);
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-fresh'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth({ clientId: undefined });

    await auth.login();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(readJson(shared.localStorage, `slotsync.registration.${scope}`)?.clientId).toBe(
      'dyn-fresh',
    );
  });

  it('ignores a stored registration with a corrupt payload and registers anew', async () => {
    const shared = { localStorage: memoryStorage(), sessionStorage: memoryStorage() };
    const scope = storageScope(undefined);
    shared.localStorage.setItem(`slotsync.registration.${scope}`, '{not-json');
    installWindow('https://app.test/app', shared);
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-fresh'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth({ clientId: undefined });

    await auth.login();

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(readJson(shared.localStorage, `slotsync.registration.${scope}`)?.clientId).toBe(
      'dyn-fresh',
    );
  });

  it('rejects dynamic registration when localStorage is unavailable', async () => {
    const { localStorage } = installWindow();
    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      get() {
        throw new Error('storage blocked');
      },
    });
    const fetchMock = vi.fn().mockResolvedValue(registrationResponse('dyn-1'));
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth({ clientId: undefined });

    await expect(auth.login()).rejects.toMatchObject({
      code: 'storage_unavailable',
      message: 'Local storage is unavailable; cannot persist dynamic client registration.',
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(localStorage.length).toBe(0);
  });

  it('rejects starting PKCE login when sessionStorage is unavailable', async () => {
    const { calls } = installWindow();
    Object.defineProperty(window, 'sessionStorage', {
      configurable: true,
      get() {
        throw new Error('storage blocked');
      },
    });
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const auth = makeAuth();

    await expect(auth.login()).rejects.toMatchObject({
      code: 'storage_unavailable',
      message: 'Session storage is unavailable; cannot start PKCE login.',
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(calls).toEqual([]);
  });
});
