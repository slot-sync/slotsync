import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, requestJson } from '../src/lib/api.js';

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
