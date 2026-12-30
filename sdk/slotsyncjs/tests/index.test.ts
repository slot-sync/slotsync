import { afterEach, describe, expect, it, vi } from 'vitest';

import { CidDeletedError, ScopeDeniedError, SlotSyncError } from '../src/errors.js';
import {
  DEFAULT_POLICY,
  compareVersions,
  createSlotSync,
  parseVersionToken,
  policyEditUrl,
  versionEquals,
  versionToken,
} from '../src/index.js';
import type { Policy, SlotSync } from '../src/index.js';
import type { SlotSyncOptions } from '../src/types.js';

function memoryStorage(): Storage {
  const map = new Map<string, string>();
  return {
    get length() {
      return map.size;
    },
    clear: () => map.clear(),
    getItem: (key) => map.get(key) ?? null,
    key: (index) => [...map.keys()][index] ?? null,
    removeItem: (key) => {
      map.delete(key);
    },
    setItem: (key, value) => {
      map.set(key, value);
    },
  };
}

function installBrowser(): void {
  vi.stubGlobal('window', {
    location: {
      origin: 'https://app.test',
      href: 'https://app.test/app',
      assign: vi.fn(),
      replace: vi.fn(),
    },
    history: { state: null, replaceState: vi.fn() },
    localStorage: memoryStorage(),
    sessionStorage: memoryStorage(),
    addEventListener: vi.fn(),
  });
  vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
}

function makeClient(overrides: Partial<SlotSyncOptions> = {}): SlotSync {
  return createSlotSync({
    gatewayUrl: 'https://api.test',
    redirectUri: 'https://app.test/cb',
    cid: 'cid',
    accessToken: 'token',
    ...overrides,
  });
}

function json(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function captureError(fn: () => unknown): SlotSyncError {
  try {
    fn();
  } catch (error) {
    return error as SlotSyncError;
  }
  throw new Error('Expected the call to throw');
}

async function flush(rounds = 50): Promise<void> {
  for (let round = 0; round < rounds; round += 1) {
    await Promise.resolve();
  }
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('createSlotSync environment and option validation', () => {
  it('requires a browser environment', () => {
    vi.stubGlobal('window', undefined);
    vi.stubGlobal('document', undefined);

    const error = captureError(() =>
      createSlotSync({ redirectUri: 'https://app.test/cb', cid: 'cid' }),
    );

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error.code).toBe('unsupported_environment');
    expect(error.message).toBe(
      'The browser entry needs window, document and IndexedDB; use @slot-sync/slotsyncjs/node on non-browser runtimes.',
    );
  });

  it.each<[string, Partial<SlotSyncOptions>, string]>([
    ['empty redirectUri', { redirectUri: '' }, 'redirectUri is required.'],
    ['empty cid', { cid: '' }, 'cid is required.'],
    ['empty clientId', { clientId: '' }, 'clientId is required.'],
    [
      'empty injected accessToken',
      { accessToken: '' },
      'accessToken must not be empty when injecting tokens.',
    ],
    [
      'refreshToken without accessToken',
      { accessToken: undefined, refreshToken: 'refresh' },
      'accessToken is required when injecting tokens.',
    ],
    [
      'expiresAt without accessToken',
      { accessToken: undefined, expiresAt: 123 },
      'accessToken is required when injecting tokens.',
    ],
    ['pollInterval below 1000 ms', { pollInterval: 999 }, 'pollInterval must be at least 1000 ms.'],
    ['non-finite pollInterval', { pollInterval: Number.NaN }, 'pollInterval must be at least 1000 ms.'],
    ['invalid gatewayUrl', { gatewayUrl: 'http://[' }, 'gatewayUrl is not a valid URL.'],
  ])('rejects %s with invalid_options', (_name, overrides, message) => {
    installBrowser();
    const error = captureError(() =>
      createSlotSync({
        redirectUri: 'https://app.test/cb',
        cid: 'cid',
        accessToken: 'token',
        ...overrides,
      }),
    );

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error.code).toBe('invalid_options');
    expect(error.message).toBe(message);
  });

  it('accepts the minimum pollInterval of 1000 ms and injected refresh tokens', () => {
    installBrowser();
    expect(() =>
      createSlotSync({
        redirectUri: 'https://app.test/cb',
        cid: 'cid',
        accessToken: 'token',
        refreshToken: 'refresh',
        expiresAt: Date.now() + 120_000,
        pollInterval: 1000,
      }),
    ).not.toThrow();
  });

  it('exposes the injected token status through the facade', () => {
    installBrowser();

    expect(makeClient().auth.status).toBe('authenticated');
    expect(makeClient({ expiresAt: Date.now() + 120_000 }).auth.status).toBe('authenticated');
    expect(makeClient({ expiresAt: Date.now() - 1 }).auth.status).toBe('expired');

    const anonymous = createSlotSync({
      gatewayUrl: 'https://api.test',
      redirectUri: 'https://app.test/cb',
      cid: 'cid',
    });
    expect(anonymous.auth.status).toBe('anonymous');
  });

  it('does not allow login/logout when tokens are injected', async () => {
    installBrowser();
    const client = makeClient();
    await expect(client.auth.login()).rejects.toMatchObject({ code: 'injected_tokens' });
    await expect(client.auth.logout()).rejects.toMatchObject({ code: 'injected_tokens' });
    expect(client.auth.status).toBe('authenticated');
  });
});

describe('createSlotSync facade wiring', () => {
  it('routes get() through the gateway URL, cid and injected bearer token', async () => {
    installBrowser();
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/slots/doc')) {
        return new Response('hello', { status: 200, headers: { ETag: '2:3' } });
      }
      if (url.endsWith('/slots/doc/checkpoint')) return new Response(null, { status: 204 });
      return json({ error: 'not_found', message: 'unexpected request' }, 404);
    });
    vi.stubGlobal('fetch', fetchMock);

    const value = await makeClient().get('doc');

    expect(value && new TextDecoder().decode(value)).toBe('hello');
    expect(fetchMock.mock.calls.map(([input]) => String(input))).toEqual([
      'https://api.test/dp/v1/clients/cid/slots/doc',
      'https://api.test/dp/v1/clients/cid/slots/doc/checkpoint',
    ]);
    const [, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(init.method).toBe('GET');
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer token');
  });

  it('routes put() to an authenticated octet-stream PUT', async () => {
    installBrowser();
    const fetchMock = vi.fn().mockResolvedValue(json({ version: 7, incarnation: 1 }));
    vi.stubGlobal('fetch', fetchMock);

    await makeClient().put('doc', 'hello');

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/dp/v1/clients/cid/slots/doc');
    expect(init.method).toBe('PUT');
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer token');
    expect(new Headers(init.headers).get('Content-Type')).toBe('application/octet-stream');
    expect(new TextDecoder().decode(init.body as ArrayBuffer)).toBe('hello');
  });

  it('serialises a list range and returns the parsed list response', async () => {
    installBrowser();
    const body = {
      slots: [
        {
          sid: 'doc',
          version: 3,
          incarnation: 1,
          size: 5,
          updated_at: '2026-01-01T00:00:00.000Z',
        },
      ],
      total: 1,
    };
    const fetchMock = vi.fn().mockResolvedValue(json(body));
    vi.stubGlobal('fetch', fetchMock);

    const result = await makeClient().list({ start: 10, end: 20 });

    expect(result).toEqual(body);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/dp/v1/clients/cid/slots?start=10&end=20');
    expect(init.method).toBe('GET');
  });

  it('reads the policy from the cid policy endpoint', async () => {
    installBrowser();
    const fetchMock = vi.fn().mockResolvedValue(json(DEFAULT_POLICY));
    vi.stubGlobal('fetch', fetchMock);

    await expect(makeClient().policy.get()).resolves.toEqual(DEFAULT_POLICY);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/dp/v1/clients/cid/policy');
    expect(init.method).toBe('GET');
  });

  it('builds a WebUI policy edit URL carrying the merged policy', () => {
    installBrowser();
    const client = makeClient({ policy: { retention: { top: 9 } } });

    const editUrl = new URL(client.policy.editUrl());

    expect(editUrl.origin).toBe('https://api.test');
    expect(editUrl.pathname).toBe('/policy');
    expect(editUrl.searchParams.get('tab')).toBeNull();
    expect(editUrl.searchParams.get('cid')).toBe('cid');
    const encoded = editUrl.searchParams.get('policy') ?? '';
    expect(encoded).toMatch(/^[A-Za-z0-9_-]+$/);
    const normalized = encoded.replace(/-/g, '+').replace(/_/g, '/');
    const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
    const decoded = new TextDecoder().decode(
      Uint8Array.from(atob(padded), (char) => char.charCodeAt(0)),
    );
    expect(JSON.parse(decoded)).toEqual({
      ...DEFAULT_POLICY,
      retention: { ...DEFAULT_POLICY.retention, top: 9 },
    });
  });

  it('matches the stateless policyEditUrl builder for a PolicyConfig override', () => {
    installBrowser();
    const options = {
      gatewayUrl: 'https://api.test/gateway/',
      cid: 'cid',
      policy: { retention: { top: 9 } },
    };

    expect(policyEditUrl(options)).toBe(makeClient(options).policy.editUrl());
  });

  it('matches the stateless policyEditUrl builder for a complete Policy', () => {
    installBrowser();
    const gatewayUrl = 'https://api.test/gateway/';
    const cid = 'cid';
    const policy: Policy = {
      ...DEFAULT_POLICY,
      retention: { ...DEFAULT_POLICY.retention, window: '2d', top: 7, rank: 'recency' },
    };

    expect(policyEditUrl({ gatewayUrl, cid, policy })).toBe(
      makeClient({ gatewayUrl, cid, policy }).policy.editUrl(),
    );
  });

  it('trims a trailing slash from an explicit gatewayUrl and supports relative gateway URLs', async () => {
    installBrowser();
    const fetchMock = vi.fn(async (_input: RequestInfo | URL) =>
      json({ error: 'slot_not_found', message: 'missing' }, 404),
    );
    vi.stubGlobal('fetch', fetchMock);

    await makeClient({ gatewayUrl: 'https://api.test/gateway/' }).get('missing');
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe(
      'https://api.test/gateway/dp/v1/clients/cid/slots/missing',
    );

    fetchMock.mockClear();
    await makeClient({ gatewayUrl: '/gateway/' }).get('missing');
    expect(String(fetchMock.mock.calls[0]?.[0])).toBe(
      'https://app.test/gateway/dp/v1/clients/cid/slots/missing',
    );
  });

  it('emits auth-expired when an injected token is rejected with 401', async () => {
    installBrowser();
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'invalid_token', message: 'expired' }, 401)),
    );
    const client = makeClient();
    const listener = vi.fn();
    const off = client.on('auth-expired', listener);

    await expect(client.get('doc')).rejects.toBeInstanceOf(SlotSyncError);
    expect(listener).toHaveBeenCalledTimes(1);
    const emitted = listener.mock.calls[0]?.[0] as SlotSyncError;
    expect(emitted).toBeInstanceOf(SlotSyncError);
    expect(emitted.status).toBe(401);
    expect(emitted.code).toBe('invalid_token');

    off();
    expect(client.auth.status).toBe('authenticated');
  });

  it('emits scope-denied for a 403 response', async () => {
    installBrowser();
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'insufficient_scope', message: 'denied' }, 403)),
    );
    const client = makeClient();
    const listener = vi.fn();
    client.on('scope-denied', listener);

    await expect(client.get('doc')).rejects.toBeInstanceOf(ScopeDeniedError);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener.mock.calls[0]?.[0]).toBeInstanceOf(ScopeDeniedError);
  });

  it('emits cid-deleted for a 404 cid_not_found response', async () => {
    installBrowser();
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'cid_not_found', message: 'gone' }, 404)),
    );
    const client = makeClient();
    const listener = vi.fn();
    client.on('cid-deleted', listener);

    await expect(client.get('doc')).rejects.toBeInstanceOf(CidDeletedError);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener.mock.calls[0]?.[0]).toBeInstanceOf(CidDeletedError);
  });

  it('subscribe() opens the change stream and dispatches refreshed values to the listener', async () => {
    installBrowser();
    const encoder = new TextEncoder();
    let controller!: ReadableStreamDefaultController<Uint8Array>;
    const body = new ReadableStream<Uint8Array>({
      start(source) {
        controller = source;
      },
    });
    let slotReads = 0;
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url.endsWith('/events')) {
        return new Response(body, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
        });
      }
      if (url.endsWith('/slots/doc/checkpoint')) return new Response(null, { status: 204 });
      if (url.endsWith('/slots/doc')) {
        slotReads += 1;
        if (slotReads === 1) return json({ error: 'slot_not_found', message: 'missing' }, 404);
        return new Response('fresh', { status: 200, headers: { ETag: '1:2' } });
      }
      return json({ error: 'not_found', message: 'unexpected request' }, 404);
    });
    vi.stubGlobal('fetch', fetchMock);

    const client = makeClient();
    const received: Array<Uint8Array | null> = [];
    const unsubscribe = client.subscribe('doc', (value) => received.push(value));
    await flush();

    expect(fetchMock.mock.calls.map(([input]) => String(input))).toEqual([
      'https://api.test/dp/v1/clients/cid/slots/doc',
      'https://api.test/dp/v1/clients/cid/events',
    ]);
    const [, eventsInit] = fetchMock.mock.calls[1] as unknown as [string, RequestInit];
    expect(new Headers(eventsInit.headers).get('Accept')).toBe('text/event-stream');
    expect(received).toEqual([]);

    controller.enqueue(
      encoder.encode(
        'event: ready\ndata: {}\n\nevent: change\ndata: {"op":"upsert","sid":"doc","version":3,"incarnation":0}\n\n',
      ),
    );
    await flush();

    expect(received).toHaveLength(1);
    expect(received[0] && new TextDecoder().decode(received[0])).toBe('fresh');

    unsubscribe();
    await flush();
  });
});

describe('public facade exports', () => {
  it('re-exports the version helpers and default policy', () => {
    expect(versionToken({ incarnation: 2, version: 3 })).toBe('2:3');
    expect(parseVersionToken('W/"2:3"')).toEqual({ incarnation: 2, version: 3 });
    expect(versionEquals({ incarnation: 2, version: 3 }, { incarnation: 2, version: 3 })).toBe(true);
    expect(
      compareVersions({ incarnation: 2, version: 3 }, { incarnation: 2, version: 4 }),
    ).toBeLessThan(0);
    expect(DEFAULT_POLICY.v).toBe(1);
    expect(DEFAULT_POLICY.retention.top).toBe(5);
  });
});

describe('createSlotSync construction-time policy validation (#22)', () => {
  function makeOAuthClient(policy: unknown): () => unknown {
    return () =>
      createSlotSync({
        redirectUri: 'https://app.test/cb',
        cid: 'cid',
        policy: policy as unknown as SlotSyncOptions['policy'],
      });
  }

  it('throws a native TypeError naming the failing field for a plain-JS caller', () => {
    installBrowser();
    const build = makeOAuthClient({ retention: { top: 'five' } });

    expect(build).toThrow(TypeError);
    expect(build).toThrow(/policy\.retention\.top/);
    expect(build).not.toThrow(SlotSyncError);
  });

  it('accepts a partial policy: the merged result is validated, not the input', () => {
    installBrowser();
    // `mergePolicy` completes the missing retention fields from the defaults,
    // so the merged policy the server would receive is complete.
    expect(makeOAuthClient({ v: 1, retention: { window: '1w' } })).not.toThrow();
  });

  it('rejects a field explicitly nulled by the caller', () => {
    installBrowser();
    expect(makeOAuthClient({ retention: { min_age: null } })).toThrow(
      /policy\.retention\.min_age/,
    );
  });

  it('rejects an invalid window before any redirect happens', () => {
    installBrowser();
    expect(makeOAuthClient({ retention: { window: 'soon' } })).toThrow(
      /policy\.retention\.window/,
    );
  });

  it('accepts an unknown positive-integer spec version', () => {
    installBrowser();
    expect(makeOAuthClient({ v: 2, retention: {} })).not.toThrow();
  });

  it('skips validation in injected-token mode', () => {
    installBrowser();
    expect(() =>
      createSlotSync({
        redirectUri: 'https://app.test/cb',
        cid: 'cid',
        accessToken: 'token',
        policy: { retention: { top: 'five' } } as unknown as SlotSyncOptions['policy'],
      }),
    ).not.toThrow();
  });

  it('passes policy.get() responses through unvalidated', async () => {
    installBrowser();
    const serverPolicy = { v: 7, retention: { unexpected: 'shape' } };
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => json(serverPolicy)),
    );

    await expect(makeClient().policy.get()).resolves.toEqual(serverPolicy);
  });
});
