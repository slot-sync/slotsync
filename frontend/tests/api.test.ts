import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, requestBytes, requestJson } from '../src/lib/api.js';

interface Call {
  url: string;
  init: RequestInit;
}

function mockResponse(status: number, body: string): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => JSON.parse(body) as unknown,
    text: async () => body,
  } as unknown as Response;
}

function mockBytesResponse(status: number, bytes: Uint8Array): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => {
      throw new SyntaxError('not json');
    },
    text: async () => '',
    arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
  } as unknown as Response;
}

function stubFetch(response: Response): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return response;
  });
  return calls;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('requestJson', () => {
  it('sends JSON bodies with the default POST method', async () => {
    const calls = stubFetch(mockResponse(200, '{"ok":true}'));
    const result = await requestJson<{ ok: boolean }>('/api/test', { body: { email: 'a@b.c' } });
    expect(result).toEqual({ ok: true });
    expect(calls[0].url).toBe('/api/test');
    expect(calls[0].init.method).toBe('POST');
    expect(calls[0].init.credentials).toBe('same-origin');
    expect(calls[0].init.body).toBe('{"email":"a@b.c"}');
    expect((calls[0].init.headers as Record<string, string>)['Content-Type']).toBe('application/json');
  });

  it('uses the explicit method and does not add a body when none is supplied', async () => {
    const calls = stubFetch(mockResponse(200, ''));
    await requestJson<void>('/api/test', { method: 'DELETE' });
    expect(calls[0].init.method).toBe('DELETE');
    expect(calls[0].init.body).toBeUndefined();
  });

  it('returns undefined for 204 and empty success bodies', async () => {
    stubFetch(mockResponse(204, ''));
    await expect(requestJson<void>('/api/empty')).resolves.toBeUndefined();
    stubFetch(mockResponse(200, ''));
    await expect(requestJson<void>('/api/empty')).resolves.toBeUndefined();
  });

  it('parses the backend error body into ApiError', async () => {
    stubFetch(mockResponse(409, JSON.stringify({ error: 'conflict', message: 'email already registered' })));
    const error = await requestJson<void>('/api/test').catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 409, code: 'conflict', message: 'email already registered' });
  });

  it('falls back to a default error when the response is not JSON', async () => {
    stubFetch({
      ok: false,
      status: 502,
      json: async () => {
        throw new SyntaxError('not json');
      },
    } as unknown as Response);
    const error = await requestJson<void>('/api/test').catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 502, code: 'unknown_error', message: '请求失败（HTTP 502）' });
  });
});

describe('requestBytes', () => {
  it('reads raw response bytes with the control-plane session', async () => {
    const bytes = new Uint8Array([0, 1, 127, 128, 255]);
    const calls = stubFetch(mockBytesResponse(200, bytes));
    const result = await requestBytes('/cp/v1/value', { headers: { 'X-Test': 'yes' } });
    expect(result).toBeInstanceOf(Uint8Array);
    expect(Array.from(result)).toEqual([0, 1, 127, 128, 255]);
    expect(calls[0].url).toBe('/cp/v1/value');
    expect(calls[0].init.method).toBe('GET');
    expect(calls[0].init.credentials).toBe('same-origin');
    expect(calls[0].init.headers).toEqual({
      Accept: 'application/octet-stream',
      'X-Test': 'yes',
    });
  });

  it('turns 410 gone responses into ApiError', async () => {
    stubFetch(
      mockResponse(410, JSON.stringify({ error: 'gone', message: 'version content has been reclaimed' })),
    );
    const error = await requestBytes('/cp/v1/value').catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({
      status: 410,
      code: 'gone',
      message: 'version content has been reclaimed',
    });
  });

  it('turns 404 responses into ApiError', async () => {
    stubFetch(mockResponse(404, JSON.stringify({ error: 'not_found', message: 'version not found' })));
    const error = await requestBytes('/cp/v1/value').catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 404, code: 'not_found' });
  });
});
