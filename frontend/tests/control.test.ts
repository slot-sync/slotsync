import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../src/lib/api.js';
import {
  describeApiError,
  formatBytes,
  listClients,
  revokeToken,
  shortId,
} from '../src/lib/control.js';

interface Call {
  url: string;
  init: RequestInit;
}

function stubJson(responses: unknown[]): Call[] {
  const calls: Call[] = [];
  const queue = [...responses];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    const payload = queue.shift();
    return {
      ok: true,
      status: 200,
      text: async () => (payload === undefined ? '' : JSON.stringify(payload)),
    } as unknown as Response;
  });
  return calls;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('control-plane requests', () => {
  it('fetches the remaining pages when the first page is truncated', async () => {
    const calls = stubJson([
      { total: 2, clients: [{ cid: 'a' }] },
      { total: 2, clients: [{ cid: 'a' }, { cid: 'b' }] },
    ]);
    await expect(listClients()).resolves.toEqual([{ cid: 'a' }, { cid: 'b' }]);
    expect(calls.map((call) => call.url)).toEqual([
      '/cp/v1/clients',
      '/cp/v1/clients?start=0&end=2',
    ]);
  });

  it('returns an empty list when total is zero', async () => {
    const calls = stubJson([{ total: 0, clients: [] }]);
    await expect(listClients()).resolves.toEqual([]);
    expect(calls).toHaveLength(1);
  });

  it('revokes tokens and URLs with DELETE', async () => {
    const calls = stubJson([]);
    await revokeToken('token/1');
    expect(calls[0].url).toBe('/cp/v1/tokens/token%2F1');
    expect(calls[0].init.method).toBe('DELETE');
  });
});

describe('general API error messages', () => {
  it('describes session, permission, verification and generic failures', () => {
    expect(describeApiError(new ApiError(401, 'unauthorized', 'no session'))).toBe('登录已失效，请重新登录。');
    expect(describeApiError(new ApiError(403, 'forbidden', 'nope'))).toBe('没有执行该操作的权限。');
    expect(describeApiError(new ApiError(403, 'email_verification_required', 'x'))).toBe('请先验证邮箱后再继续。');
    expect(describeApiError(new ApiError(429, 'rate_limited', 'x'))).toBe('操作过于频繁，请稍后再试。');
    expect(describeApiError(new ApiError(404, 'not_found', 'slot not found'))).toBe('slot not found');
    expect(describeApiError(new ApiError(500, 'internal', ''))).toBe('请求失败（HTTP 500）。');
    expect(describeApiError(new Error('offline'))).toBe('offline');
    expect(describeApiError(null)).toBe('请求失败，请稍后重试。');
  });
});

describe('formatting helpers', () => {
  it('formats byte sizes and short ids', () => {
    expect(formatBytes(0)).toBe('0 B');
    expect(formatBytes(1536)).toBe('1.50 KB');
    expect(formatBytes(10 * 1024)).toBe('10.0 KB');
    expect(shortId('1234567890')).toBe('12345678…');
    expect(shortId('short')).toBe('short');
  });
});
