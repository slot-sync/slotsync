import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CidDeletedError,
  NetworkError,
  RateLimitedError,
  ScopeDeniedError,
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
  vi.useRealTimers();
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

describe('HttpClient authentication and error mapping', () => {
  it('fails with not_authenticated without calling fetch when there is no access token', async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const client = makeClient({ getAccessToken: async () => null });

    await expect(client.getSlot('a')).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'not_authenticated',
      status: 401,
      message: 'Not authenticated. Call auth.login() first.',
    });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('never refreshes an injected token and reports the 401 to the host', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(json({ error: 'invalid_token', message: 'injected token rejected' }, 401));
    vi.stubGlobal('fetch', fetchMock);
    const refresh = vi.fn(async () => true);
    const onInjectedAuthRejected = vi.fn();
    const client = makeClient({
      isInjected: true,
      refreshAccessToken: refresh,
      onInjectedAuthRejected,
    });

    const error = await client.getSlot('a').catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error).toMatchObject({
      code: 'invalid_token',
      status: 401,
      message: 'injected token rejected',
    });
    expect(refresh).not.toHaveBeenCalled();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(onInjectedAuthRejected).toHaveBeenCalledWith(error);
  });

  it('throws the parsed 401 error when refresh is refused', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(json({ error: 'invalid_token', message: 'expired' }, 401));
    vi.stubGlobal('fetch', fetchMock);
    const refresh = vi.fn(async () => false);
    const onInjectedAuthRejected = vi.fn();

    await expect(
      makeClient({ refreshAccessToken: refresh, onInjectedAuthRejected }).getSlot('a'),
    ).rejects.toMatchObject({ code: 'invalid_token', status: 401, message: 'expired' });

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(refresh).toHaveBeenCalledOnce();
    expect(onInjectedAuthRejected).not.toHaveBeenCalled();
  });

  it('retries a 401 at most once even when refresh keeps succeeding', async () => {
    const fetchMock = vi
      .fn()
      .mockImplementation(async () =>
        json({ error: 'invalid_token', message: 'still expired' }, 401),
      );
    vi.stubGlobal('fetch', fetchMock);
    const refresh = vi.fn(async () => true);

    await expect(makeClient({ refreshAccessToken: refresh }).listSlots()).rejects.toMatchObject({
      code: 'invalid_token',
      status: 401,
    });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it('maps 403 to ScopeDeniedError, keeps the server code, and emits the callback', async () => {
    const onScopeDenied = vi.fn();
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'write_denied', message: 'read only' }, 403)),
    );

    const error = await makeClient({ onScopeDenied })
      .putSlot('a', new TextEncoder().encode('x'))
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(ScopeDeniedError);
    expect(error).toMatchObject({ code: 'write_denied', status: 403, message: 'read only' });
    expect(onScopeDenied).toHaveBeenCalledWith(error);
  });

  it('defaults a 403 without an error code to insufficient_scope', async () => {
    const onScopeDenied = vi.fn();
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValue(new Response('nope', { status: 403, statusText: 'Forbidden' })),
    );

    await expect(makeClient({ onScopeDenied }).listSlots()).rejects.toMatchObject({
      name: 'ScopeDeniedError',
      code: 'insufficient_scope',
      status: 403,
      message: 'Forbidden',
    });
    expect(onScopeDenied).toHaveBeenCalledOnce();
  });

  it('only treats a 404 cid_not_found as a deleted CID', async () => {
    const onCidDeleted = vi.fn();
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'not_found', message: 'no such route' }, 404)),
    );

    const error = await makeClient({ onCidDeleted })
      .getSlot('a')
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error).not.toBeInstanceOf(CidDeletedError);
    expect(error).toMatchObject({ code: 'not_found', status: 404, message: 'no such route' });
    expect(onCidDeleted).not.toHaveBeenCalled();
  });

  it('falls back to the status text when the error body is not JSON', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response('<html>bad gateway</html>', { status: 502, statusText: 'Bad Gateway' }),
      ),
    );

    const error = await makeClient()
      .listSlots()
      .catch((caught: unknown) => caught);

    expect(error).toMatchObject({ name: 'SlotSyncError', status: 502, message: 'Bad Gateway' });
    expect((error as SlotSyncError).code).toBeUndefined();
  });

  it('parses an HTTP-date Retry-After relative to the current time', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-01-01T00:00:00.000Z'));
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        json({ error: 'rate_limited', message: 'slow down' }, 429, {
          'Retry-After': 'Thu, 01 Jan 2026 00:00:09 GMT',
        }),
      ),
    );

    const error = await makeClient()
      .listSlots()
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(RateLimitedError);
    expect((error as RateLimitedError).retryAfter).toBe(9);
  });

  it.each([
    ['missing', null],
    ['negative', '-3'],
    ['unparseable', 'soon'],
  ])('treats a %s Retry-After header as zero seconds', async (_label, retryAfter) => {
    const headers: Record<string, string> =
      retryAfter === null ? {} : { 'Retry-After': retryAfter };
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'rate_limited', message: 'slow' }, 429, headers)),
    );

    const error = await makeClient()
      .listSlots()
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(RateLimitedError);
    expect((error as RateLimitedError).retryAfter).toBe(0);
  });

  it('preserves the fetch failure as the cause of NetworkError', async () => {
    const cause = new TypeError('offline');
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(cause));

    const error = await makeClient()
      .listSlots()
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(NetworkError);
    expect(error).toMatchObject({ code: 'network_error', message: 'Network request failed.' });
    expect((error as NetworkError).cause).toBe(cause);
  });
});

describe('HttpClient request construction and response parsing', () => {
  it('percent-encodes client and slot ids in request paths', async () => {
    const fetchMock = vi.fn().mockResolvedValue(slot('x', 1, 1));
    vi.stubGlobal('fetch', fetchMock);

    await makeClient({ cid: 'cid/with space' }).getSlot('sid?x=1/2');

    expect(fetchMock.mock.calls[0]?.[0]).toBe(
      'https://api.test/dp/v1/clients/cid%2Fwith%20space/slots/sid%3Fx%3D1%2F2',
    );
  });

  it('PUTs raw bytes as octet-stream and copies the payload into an ArrayBuffer', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(json({ version: 2, incarnation: 5 }));
    vi.stubGlobal('fetch', fetchMock);
    const payload = new TextEncoder().encode('payload');

    const version = await makeClient().putSlot('a', payload);

    expect(version).toEqual({ version: 2, incarnation: 5 });
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/dp/v1/clients/client/slots/a');
    expect(init.method).toBe('PUT');
    const headers = new Headers(init.headers);
    expect(headers.get('Content-Type')).toBe('application/octet-stream');
    expect(headers.get('Authorization')).toBe('Bearer token');
    expect(init.cache).toBe('no-store');
    expect(init.body).toBeInstanceOf(ArrayBuffer);
    expect(init.body).not.toBe(payload.buffer);
    expect(new TextDecoder().decode(new Uint8Array(init.body as ArrayBuffer))).toBe('payload');
    expect(new TextDecoder().decode(payload)).toBe('payload');
  });

  it.each([
    ['a missing version', json({ incarnation: 1 })],
    ['a fractional version', json({ version: 1.5, incarnation: 1 })],
    ['a string version', json({ version: '3', incarnation: 1 })],
    ['a non-JSON body', new Response('oops', { status: 200 })],
  ])('rejects a PUT response with %s as invalid_response', async (_label, response) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response));

    await expect(
      makeClient().putSlot('a', new TextEncoder().encode('x')),
    ).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'invalid_response',
      message: 'PUT response is missing a numeric version.',
    });
  });

  it.each([
    ['missing', { version: 3 }, 0],
    ['non-integer', { version: 3, incarnation: 1.5 }, 0],
    ['non-numeric', { version: 3, incarnation: 'one' }, 0],
    ['integer', { version: 3, incarnation: 2 }, 2],
  ])('maps a %s incarnation in a PUT response', async (_label, body, incarnation) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(json(body)));

    await expect(
      makeClient().putSlot('a', new TextEncoder().encode('x')),
    ).resolves.toEqual({ version: 3, incarnation });
  });

  it('treats 404 slot_not_found on DELETE as successful convergence', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'slot_not_found', message: 'missing' }, 404)),
    );

    await expect(makeClient().deleteSlot('a')).resolves.toBeUndefined();
  });

  it('still rejects a DELETE for a deleted CID', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'cid_not_found', message: 'gone' }, 404)),
    );

    await expect(makeClient().deleteSlot('a')).rejects.toBeInstanceOf(CidDeletedError);
  });

  it('lists slots and encodes an optional range as query parameters', async () => {
    const responseBody = {
      slots: [{ sid: 'a', version: 2, incarnation: 1, size: 3, updated_at: '2026-01-01T00:00:00.000Z' }],
      total: 1,
    };
    const fetchMock = vi.fn().mockImplementation(async () => json(responseBody));
    vi.stubGlobal('fetch', fetchMock);

    await expect(makeClient().listSlots({ start: 10, end: 20 })).resolves.toEqual(responseBody);
    await makeClient().listSlots();

    expect(fetchMock.mock.calls[0]?.[0]).toBe(
      'https://api.test/dp/v1/clients/client/slots?start=10&end=20',
    );
    expect(fetchMock.mock.calls[1]?.[0]).toBe('https://api.test/dp/v1/clients/client/slots');
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(init.method).toBe('GET');
  });

  it('fetches the policy document from the client path', async () => {
    const policy = {
      v: 1,
      retention: {
        window: '1w',
        min_age: 14400000000,
        top: 5,
        rank: 'age',
        expire_checkpoint: false,
        rescan_reclaimed: false,
      },
    };
    const fetchMock = vi.fn().mockResolvedValue(json(policy));
    vi.stubGlobal('fetch', fetchMock);

    await expect(makeClient().getPolicy()).resolves.toEqual(policy);
    expect(fetchMock.mock.calls[0]?.[0]).toBe('https://api.test/dp/v1/clients/client/policy');
  });

  it('opens the change stream with the event-stream Accept header', async () => {
    const stream = new Response('event: ready\ndata: {}\n\n', {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    });
    const fetchMock = vi.fn().mockResolvedValue(stream);
    vi.stubGlobal('fetch', fetchMock);

    await expect(makeClient().openChangeStream()).resolves.toBe(stream);

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/dp/v1/clients/client/events');
    expect(init.method).toBe('GET');
    expect(new Headers(init.headers).get('Accept')).toBe('text/event-stream');
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer token');
  });

  it('requests a patch with encoded base/current versions and parses its headers', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(new Uint8Array([1, 2, 3]), {
        status: 200,
        headers: { 'X-Encoding': 'zstd-patch', 'X-Value-Version': '4:5' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const patch = await makeClient().patchSlot(
      'a/b',
      { incarnation: 1, version: 2 },
      { incarnation: 4, version: 5 },
    );

    expect(fetchMock.mock.calls[0]?.[0]).toBe(
      'https://api.test/dp/v1/clients/client/slots/a%2Fb/patch?base=1%3A2&current=4%3A5',
    );
    expect(patch.notModified).toBe(false);
    expect(patch.encoding).toBe('zstd-patch');
    expect(patch.valueVersion).toEqual({ incarnation: 4, version: 5 });
    expect([...(patch.body ?? [])]).toEqual([1, 2, 3]);
  });

  it('defaults a patch without encoding headers to a full zero-version body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(new Response(new Uint8Array([9]), { status: 200 })),
    );

    const patch = await makeClient().patchSlot(
      'a',
      { incarnation: 1, version: 2 },
      { incarnation: 1, version: 3 },
    );

    expect(patch.notModified).toBe(false);
    expect(patch.encoding).toBe('full');
    expect(patch.valueVersion).toEqual({ incarnation: 0, version: 0 });
    expect([...(patch.body ?? [])]).toEqual([9]);
  });

  it('returns notModified for a 304 patch response', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 304 })));

    await expect(
      makeClient().patchSlot('a', { incarnation: 1, version: 2 }, { incarnation: 1, version: 2 }),
    ).resolves.toEqual({ notModified: true });
  });

  it('reads the checkpoint version and bytes from a 200 response', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(new Uint8Array([7, 8]), { status: 200, headers: { 'X-Version': '2:7' } }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const checkpoint = await makeClient().checkpointSlot('a');

    expect(fetchMock.mock.calls[0]?.[0]).toBe(
      'https://api.test/dp/v1/clients/client/slots/a/checkpoint',
    );
    expect(checkpoint?.version).toEqual({ incarnation: 2, version: 7 });
    expect([...(checkpoint?.body ?? [])]).toEqual([7, 8]);
  });

  it('returns null when the slot has no checkpoint (204)', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status: 204 })));

    await expect(makeClient().checkpointSlot('a')).resolves.toBeNull();
  });
});
