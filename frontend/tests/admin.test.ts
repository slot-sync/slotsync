import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../src/lib/api.js';
import {
  describeAdminError,
  getAdminCalibration,
  getAdminSettings,
  listAdminUserCids,
  listAdminUsers,
  parseQuotaInput,
  runAdminCalibration,
  setAdminRole,
  setCidQuota,
  setUserQuota,
  updateAdminSettings,
} from '../src/lib/admin.js';

interface Call {
  url: string;
  init: RequestInit;
}

function stubJson(responses: unknown[] = []): Call[] {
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

describe('instance administration requests', () => {
  it('lists users and cids from the admin namespace', async () => {
    const calls = stubJson([{ users: [], total: 0 }, { user_id: 'u1', cids: [], total: 0 }]);
    await listAdminUsers();
    await listAdminUserCids('u 1');

    expect(calls.map((call) => call.url)).toEqual([
      '/cp/v1/admin/users',
      '/cp/v1/admin/users/u%201/cids',
    ]);
    expect(calls.map((call) => call.init.method)).toEqual(['GET', 'GET']);
  });

  it('changes a role with PUT and encodes the user id', async () => {
    const calls = stubJson([{ user_id: 'u/1', is_admin: true }]);
    await setAdminRole('u/1', true);

    expect(calls[0].url).toBe('/cp/v1/admin/users/u%2F1/role');
    expect(calls[0].init.method).toBe('PUT');
    expect(JSON.parse(String(calls[0].init.body))).toEqual({ admin: true });
  });

  it('sets or clears a personal user quota override', async () => {
    const calls = stubJson([{}, {}]);
    await setUserQuota('u1', 1024);
    await setUserQuota('u1', null);

    expect(calls.map((call) => call.init.method)).toEqual(['PUT', 'PUT']);
    expect(calls.map((call) => JSON.parse(String(call.init.body)))).toEqual([
      { max_user_bytes: 1024 },
      { max_user_bytes: null },
    ]);
  });

  it('sets or clears a cid quota override', async () => {
    const calls = stubJson([{}, {}]);
    await setCidQuota('u1', 'a/b', 99);
    await setCidQuota('u1', 'a/b', null);

    expect(calls[0].url).toBe('/cp/v1/admin/users/u1/cids/a%2Fb/quota');
    expect(calls[0].init.method).toBe('PUT');
    expect(calls.map((call) => JSON.parse(String(call.init.body)))).toEqual([
      { max_cid_bytes: 99 },
      { max_cid_bytes: null },
    ]);
  });

  it('reads and updates instance settings with only the changed keys', async () => {
    const calls = stubJson([{ settings: [] }, { settings: [] }]);
    await getAdminSettings();
    await updateAdminSettings({ 'quota.max-object-bytes': 2048, 'quota.max-user-bytes': null });

    expect(calls[0].url).toBe('/cp/v1/admin/settings');
    expect(calls[1].url).toBe('/cp/v1/admin/settings');
    expect(calls[1].init.method).toBe('PUT');
    expect(JSON.parse(String(calls[1].init.body))).toEqual({
      'quota.max-object-bytes': 2048,
      'quota.max-user-bytes': null,
    });
  });

  it('reads the last calibration and triggers a new one with POST', async () => {
    const calls = stubJson([{ calibration: null }, { id: 'c1', total_bytes: 0 }]);
    await getAdminCalibration();
    await runAdminCalibration();

    expect(calls[0].url).toBe('/cp/v1/admin/calibration');
    expect(calls[0].init.method).toBe('GET');
    expect(calls[1].url).toBe('/cp/v1/admin/calibration');
    expect(calls[1].init.method).toBe('POST');
    expect(calls[1].init.body).toBeUndefined();
  });
});

describe('admin quota input validation', () => {
  it('accepts non-negative integer byte counts, including zero', () => {
    expect(parseQuotaInput('0')).toEqual({ value: 0, error: null });
    expect(parseQuotaInput(' 1024 ')).toEqual({ value: 1024, error: null });
  });

  it('rejects empty, negative, fractional, non-numeric and unsafe values', () => {
    for (const raw of ['', '   ', '-1', '1.5', '1e3', 'abc', '9007199254740992']) {
      const parsed = parseQuotaInput(raw);
      expect(parsed.value).toBeNull();
      expect(parsed.error).toBeTruthy();
    }
  });
});

describe('admin error messages', () => {
  it('translates admin-specific backend messages', () => {
    expect(
      describeAdminError(new ApiError(409, 'conflict', 'cannot remove or demote the last admin of this instance')),
    ).toContain('最后一位管理员');
    expect(describeAdminError(new ApiError(400, 'invalid_request', 'unknown setting: quota.foo'))).toBe(
      '未知的实例参数：quota.foo',
    );
    expect(
      describeAdminError(new ApiError(400, 'invalid_request', 'quota.max-object-bytes must be a positive integer')),
    ).toBe('参数值必须是正整数。');
    expect(
      describeAdminError(
        new ApiError(400, 'invalid_request', 'max_user_bytes must be a non-negative integer or null'),
      ),
    ).toBe('配额必须是非负整数。');
  });

  it('falls back to the shared API error descriptions for permission and rate limits', () => {
    expect(describeAdminError(new ApiError(403, 'forbidden', 'admin role required'))).toBe(
      '没有执行该操作的权限。',
    );
    expect(describeAdminError(new ApiError(429, 'rate_limited', '请求过于频繁，请稍后重试'))).toBe(
      '操作过于频繁，请稍后再试。',
    );
  });
});
