import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../src/lib/api.js';
import {
  VERSION_PAGE_SIZE,
  deleteSlotVersion,
  describeVersionError,
  getSlotVersionValue,
  listSlotVersions,
  mergeVersionPages,
  newestFirst,
  newestVersionWindow,
  newerVersionWindow,
  olderVersionWindow,
  type SlotVersion,
} from '../src/lib/versionHistory.js';

interface Call {
  url: string;
  init: RequestInit;
}

function mockJsonResponse(status: number, body: unknown): Response {
  const text = body === undefined ? '' : JSON.stringify(body);
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body as unknown,
    text: async () => text,
  } as unknown as Response;
}

function mockBytesResponse(bytes: Uint8Array): Response {
  return {
    ok: true,
    status: 200,
    arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
  } as unknown as Response;
}

function stubFetch(response: Response | (() => Response)): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return typeof response === 'function' ? response() : response;
  });
  return calls;
}

function version(overrides: Partial<SlotVersion> = {}): SlotVersion {
  return {
    version: 1,
    incarnation: 0,
    created_at: '2026-01-01T00:00:00Z',
    size: 5,
    is_checkpoint: false,
    content_available: true,
    ...overrides,
  };
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('slot version API wrappers', () => {
  it('uses no range for the total-only probe', async () => {
    const calls = stubFetch(mockJsonResponse(200, { versions: [], total: 42 }));
    await expect(listSlotVersions('cid/a', 'sid#1')).resolves.toEqual({ versions: [], total: 42 });
    expect(calls[0].url).toBe('/cp/v1/clients/cid%2Fa/slots/sid%231/versions');
    expect(calls[0].init.method).toBe('GET');
    expect(calls[0].init.credentials).toBe('same-origin');
  });

  it('requests one paginated window with start and end', async () => {
    const page = { versions: [version({ version: 31 })], total: 42 };
    const calls = stubFetch(mockJsonResponse(200, page));
    await expect(
      listSlotVersions('cid', 'sid', { start: 20, end: 40 }),
    ).resolves.toEqual(page);
    expect(calls[0].url).toBe('/cp/v1/clients/cid/slots/sid/versions?start=20&end=40');
  });

  it('reads raw version content bytes', async () => {
    const bytes = new Uint8Array([0, 255, 10, 128]);
    const calls = stubFetch(mockBytesResponse(bytes));
    const result = await getSlotVersionValue('cid', 'sid', 7);
    expect(Array.from(result)).toEqual([0, 255, 10, 128]);
    expect(calls[0].url).toBe('/cp/v1/clients/cid/slots/sid/versions/7');
    expect(calls[0].init.method).toBe('GET');
    expect(calls[0].init.credentials).toBe('same-origin');
    expect(calls[0].init.headers).toEqual({ Accept: 'application/octet-stream' });
  });

  it('surfaces recent-version content errors without hiding 410', async () => {
    stubFetch(
      mockJsonResponse(410, { error: 'gone', message: 'version content has been reclaimed' }),
    );
    const error = await getSlotVersionValue('cid', 'sid', 3).catch((cause: unknown) => cause);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status: 410, code: 'gone' });
    expect(describeVersionError(error)).toBe('该版本内容已被回收，无法恢复。');
  });

  it('deletes only the selected version and accepts the 204 response', async () => {
    const calls = stubFetch(mockJsonResponse(204, undefined));
    await expect(deleteSlotVersion('cid', 'sid', 7)).resolves.toBeUndefined();
    expect(calls[0].url).toBe('/cp/v1/clients/cid/slots/sid/versions/7?recursion=false');
    expect(calls[0].init.method).toBe('DELETE');
    expect(calls[0].init.body).toBeUndefined();
  });
});

describe('version pagination windows', () => {
  it('has no window for an empty history', () => {
    expect(newestVersionWindow(0)).toBeNull();
    expect(newestVersionWindow(-3)).toBeNull();
    expect(newestVersionWindow(Number.NaN)).toBeNull();
  });

  it('starts with the newest page of a long history', () => {
    expect(newestVersionWindow(45, VERSION_PAGE_SIZE)).toEqual({ start: 25, end: 45 });
    expect(newestVersionWindow(5, VERSION_PAGE_SIZE)).toEqual({ start: 0, end: 5 });
  });

  it('walks toward older versions until offset zero', () => {
    expect(olderVersionWindow(25, VERSION_PAGE_SIZE)).toEqual({ start: 5, end: 25 });
    expect(olderVersionWindow(5, VERSION_PAGE_SIZE)).toEqual({ start: 0, end: 5 });
    expect(olderVersionWindow(0)).toBeNull();
  });

  it('walks toward newer versions without overshooting total', () => {
    expect(newerVersionWindow(5, 45, VERSION_PAGE_SIZE)).toEqual({ start: 5, end: 25 });
    expect(newerVersionWindow(25, 45, VERSION_PAGE_SIZE)).toEqual({ start: 25, end: 45 });
    expect(newerVersionWindow(45, 45, VERSION_PAGE_SIZE)).toBeNull();
    expect(newerVersionWindow(44, 45, VERSION_PAGE_SIZE)).toEqual({ start: 44, end: 45 });
  });
});

describe('version ordering and merging', () => {
  it('shows the ascending protocol list newest first without changing the input', () => {
    const input = [version({ version: 1 }), version({ version: 2 }), version({ version: 3 })];
    const shown = newestFirst(input);
    expect(shown.map((entry) => entry.version)).toEqual([3, 2, 1]);
    expect(input.map((entry) => entry.version)).toEqual([1, 2, 3]);
  });

  it('merges pages by version and keeps newest first', () => {
    const merged = mergeVersionPages(
      [version({ version: 9 }), version({ version: 8 })],
      [version({ version: 6, content_available: true }), version({ version: 7 }), version({ version: 8, size: 99 })],
    );
    expect(merged.map((entry) => entry.version)).toEqual([9, 8, 7, 6]);
    expect(merged).toHaveLength(4);
    expect(merged.find((entry) => entry.version === 8)?.size).toBe(99);
  });
});

describe('version error descriptions', () => {
  it('describes 410 and 404 with expected Chinese copy', () => {
    expect(describeVersionError(new ApiError(410, 'gone', 'gone'))).toBe(
      '该版本内容已被回收，无法恢复。',
    );
    expect(describeVersionError(new ApiError(404, 'not_found', 'missing'))).toBe(
      '版本或槽位不存在，可能已被删除。',
    );
  });

  it('falls through to the control-plane descriptions for other errors', () => {
    expect(describeVersionError(new ApiError(403, 'forbidden', 'no access'))).toBe(
      '没有执行该操作的权限。',
    );
    expect(describeVersionError(new ApiError(500, 'internal', 'boom'))).toBe('boom');
    expect(describeVersionError(new Error('网络中断'))).toBe('网络中断');
    expect(describeVersionError('unknown')).toBe('请求失败，请稍后重试。');
  });
});
