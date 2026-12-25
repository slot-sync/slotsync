import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CidDeletedError,
  NetworkError,
  RateLimitedError,
  SlotSyncError,
} from '../src/errors.js';
import { HttpClient } from '../src/http.js';

function json(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function slot(value: string, incarnation: number, version: number): Response {
  return new Response(value, { status: 200, headers: { ETag: `${incarnation}:${version}` } });
}

function makeClient(overrides: Partial<ConstructorParameters<typeof HttpClient>[0]> = {}) {
  return new HttpClient({
    baseUrl: 'https://api.test',
    cid: 'client',
    getAccessToken: async () => 'token',
    refreshAccessToken: async () => false,
    ...overrides,
  });
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('HttpClient', () => {
  it('reads a slot value and version from ETag', async () => {
    const fetchMock = vi.fn().mockResolvedValue(slot('hello', 3, 4));
    vi.stubGlobal('fetch', fetchMock);

    const result = await makeClient().getSlot('a');

    if (!result || result.notModified) throw new Error('expected a value');
    expect(new TextDecoder().decode(result.value)).toBe('hello');
    expect(result.version).toEqual({ incarnation: 3, version: 4 });
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer token');
  });

  it('sends If-None-Match and returns notModified on 304', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 304 }));
    vi.stubGlobal('fetch', fetchMock);

    const result = await makeClient().getSlot('a', '3:4');

    expect(result).toEqual({ notModified: true });
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(new Headers(init.headers).get('If-None-Match')).toBe('3:4');
  });

  it('refreshes once and retries a 401 with the new token', async () => {
    let token = 'old';
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(json({ error: 'invalid_token', message: 'expired' }, 401))
      .mockResolvedValueOnce(slot('fresh', 2, 2));
    vi.stubGlobal('fetch', fetchMock);

    const client = makeClient({
      getAccessToken: async () => token,
      refreshAccessToken: async () => {
        token = 'new';
        return true;
      },
    });

    const result = await client.getSlot('a');

    if (!result || result.notModified) throw new Error('expected a value');
    expect(new TextDecoder().decode(result.value)).toBe('fresh');
    expect(fetchMock).toHaveBeenCalledTimes(2);
    const [, secondInit] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(new Headers(secondInit.headers).get('Authorization')).toBe('Bearer new');
  });

  it('maps cid_not_found to CidDeletedError and emits the callback', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'cid_not_found', message: 'gone' }, 404)),
    );
    const onCidDeleted = vi.fn();

    await expect(makeClient({ onCidDeleted }).getSlot('a')).rejects.toBeInstanceOf(
      CidDeletedError,
    );
    expect(onCidDeleted).toHaveBeenCalledOnce();
  });

  it('waits for the cid-deleted cleanup before rejecting the request', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'cid_not_found', message: 'gone' }, 404)),
    );
    let finish!: () => void;
    const onCidDeleted = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          finish = resolve;
        }),
    );
    let settled = false;
    const pending = makeClient({ onCidDeleted })
      .getSlot('a')
      .catch((caught: unknown) => {
        settled = true;
        return caught;
      });

    await vi.waitFor(() => expect(onCidDeleted).toHaveBeenCalledOnce());
    await Promise.resolve();
    expect(settled).toBe(false);
    finish();
    expect(await pending).toBeInstanceOf(CidDeletedError);
  });

  it('injected mode reports 401 to the host without refreshing', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json({ error: 'invalid_token', message: 'bad' }, 401));
    vi.stubGlobal('fetch', fetchMock);
    const refreshAccessToken = vi.fn(async () => true);
    const onInjectedAuthRejected = vi.fn();

    await expect(
      makeClient({ isInjected: true, refreshAccessToken, onInjectedAuthRejected }).getSlot('a'),
    ).rejects.toMatchObject({ status: 401, code: 'invalid_token' });

    expect(refreshAccessToken).not.toHaveBeenCalled();
    expect(onInjectedAuthRejected).toHaveBeenCalledOnce();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('waits for refresh-triggered cleanup before rejecting a 401', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'invalid_token', message: 'expired' }, 401)),
    );
    const order: string[] = [];
    const client = makeClient({
      refreshAccessToken: async () => {
        await Promise.resolve();
        order.push('cleanup');
        return false;
      },
    });

    const error = await client.getSlot('a').catch((caught: unknown) => {
      order.push('rejected');
      return caught;
    });

    expect(error).toMatchObject({ status: 401 });
    expect(order).toEqual(['cleanup', 'rejected']);
  });

  it('propagates a network failure during refresh without retrying the request', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(json({ error: 'invalid_token', message: 'expired' }, 401));
    vi.stubGlobal('fetch', fetchMock);
    const offline = new NetworkError('offline');
    const client = makeClient({
      refreshAccessToken: async () => {
        throw offline;
      },
    });

    await expect(client.getSlot('a')).rejects.toBe(offline);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('does not refresh more than once for consecutive 401 responses', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(json({ error: 'invalid_token', message: 'still bad' }, 401));
    vi.stubGlobal('fetch', fetchMock);
    const refreshAccessToken = vi.fn(async () => true);

    await expect(makeClient({ refreshAccessToken }).getSlot('a')).rejects.toMatchObject({
      status: 401,
    });

    expect(refreshAccessToken).toHaveBeenCalledOnce();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('returns null for a missing slot when allowSlotNotFound is set', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'slot_not_found', message: 'missing' }, 404)),
    );

    await expect(makeClient().getSlot('a')).resolves.toBeNull();
  });

  it('parses Retry-After on 429', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        json({ error: 'rate_limited', message: 'slow down' }, 429, { 'Retry-After': '7' }),
      ),
    );

    const error = await makeClient()
      .listSlots()
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(RateLimitedError);
    expect((error as RateLimitedError).retryAfter).toBe(7);
  });

  it('wraps fetch failures in NetworkError', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));

    await expect(makeClient().listSlots()).rejects.toBeInstanceOf(NetworkError);
  });

  it('sends If-Match on a conditional PUT', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json({ version: 2, incarnation: 1 }));
    vi.stubGlobal('fetch', fetchMock);

    await makeClient().putSlot('a', new TextEncoder().encode('x'), { ifMatch: '1:1' });

    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    const headers = new Headers(init.headers);
    expect(headers.get('If-Match')).toBe('1:1');
    expect(headers.get('If-None-Match')).toBeNull();
  });

  it('sends If-None-Match on a create-only PUT and on a conditional DELETE', async () => {
    const putFetch = vi.fn().mockResolvedValue(json({ version: 1, incarnation: 1 }));
    vi.stubGlobal('fetch', putFetch);

    await makeClient().putSlot('a', new TextEncoder().encode('x'), { ifNoneMatch: '*' });

    const [, putInit] = putFetch.mock.calls[0] as [string, RequestInit];
    expect(new Headers(putInit.headers).get('If-None-Match')).toBe('*');
    expect(new Headers(putInit.headers).get('If-Match')).toBeNull();

    const deleteFetch = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    vi.stubGlobal('fetch', deleteFetch);

    await makeClient().deleteSlot('a', { ifMatch: '1:2' });

    const [, deleteInit] = deleteFetch.mock.calls[0] as [string, RequestInit];
    expect(new Headers(deleteInit.headers).get('If-Match')).toBe('1:2');
  });

  it('exposes 412 as a SlotSyncError with status 412', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        json({ error: 'precondition_failed', message: 'precondition failed' }, 412),
      ),
    );

    const error = await makeClient()
      .putSlot('a', new TextEncoder().encode('x'), { ifMatch: '1:1' })
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(SlotSyncError);
    expect((error as SlotSyncError).status).toBe(412);
    expect((error as SlotSyncError).code).toBe('precondition_failed');
  });
});
