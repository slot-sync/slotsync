import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../src/lib/api.js';
import {
  checkPassword,
  clearPendingVerification,
  deleteAccount,
  describeAccountError,
  login,
  MAX_PASSWORD_BYTES,
  readPendingVerification,
  rememberPendingVerification,
} from '../src/lib/account.js';

interface Call {
  url: string;
  init: RequestInit;
}

function stubLastCall(): Call[] {
  const calls: Call[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return {
      ok: true,
      status: 200,
      text: async () => '{"user_id":"u1","email_verified":false}',
    } as unknown as Response;
  });
  return calls;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('account API', () => {
  it('logs in with an optional TOTP code', async () => {
    const calls = stubLastCall();
    await login('a@b.c', 'password', '123456');
    expect(calls[0].url).toBe('/cp/v1/account/login');
    expect(JSON.parse(String(calls[0].init.body))).toEqual({
      email: 'a@b.c',
      password: 'password',
      totp_code: '123456',
    });

    const second = stubLastCall();
    await login('a@b.c', 'password');
    expect(JSON.parse(String(second[0].init.body))).toEqual({ email: 'a@b.c', password: 'password' });
  });

  it('deletes the account through the control-plane endpoint', async () => {
    const calls = stubLastCall();
    await deleteAccount('password');
    expect(calls[0].url).toBe('/cp/v1/account');
    expect(calls[0].init.method).toBe('DELETE');
    expect(JSON.parse(String(calls[0].init.body))).toEqual({ password: 'password' });
  });
});

describe('password checks and error messages', () => {
  it('enforces the minimum character and maximum byte rules', () => {
    expect(checkPassword('short')).toMatch(/至少/);
    expect(checkPassword('a'.repeat(MAX_PASSWORD_BYTES + 1))).toMatch(/72/);
    expect(checkPassword('12345678')).toBeNull();
  });

  it('translates known backend messages', () => {
    expect(describeAccountError(new ApiError(400, 'bad_request', 'invalid email or password'))).toBe(
      '邮箱或密码不正确。',
    );
    expect(describeAccountError(new ApiError(409, 'conflict', 'anything'))).toBe('该邮箱已注册，请直接登录。');
    expect(describeAccountError(new ApiError(401, 'unauthorized', 'anything'))).toBe('邮箱或密码不正确。');
    expect(describeAccountError(new ApiError(400, 'totp_required', 'anything'))).toBe(
      '该账号已开启两步验证，请输入动态码。',
    );
    expect(describeAccountError(new ApiError(400, 'bad_request', 'some new error'))).toBe('some new error');
    expect(describeAccountError(new Error('network down'))).toBe('network down');
  });
});

describe('pending email verification hint', () => {
  function stubSessionStorage(): Map<string, string> {
    const items = new Map<string, string>();
    vi.stubGlobal('sessionStorage', {
      getItem: (key: string) => items.get(key) ?? null,
      setItem: (key: string, value: string) => items.set(key, value),
      removeItem: (key: string) => items.delete(key),
    });
    return items;
  }

  it('remembers a pending account email and clears it once verified', () => {
    stubSessionStorage();
    rememberPendingVerification('pending@example.com', false);
    expect(readPendingVerification()).toEqual({
      email: 'pending@example.com',
      email_verified: false,
    });

    rememberPendingVerification('pending@example.com', true);
    expect(readPendingVerification()).toBeNull();
  });

  it('clears the hint and ignores malformed storage values', () => {
    const items = stubSessionStorage();
    rememberPendingVerification('pending@example.com', false);
    clearPendingVerification();
    expect(readPendingVerification()).toBeNull();

    items.set('slotsync.dashboard.pendingVerification', 'not json');
    expect(readPendingVerification()).toBeNull();
    items.set(
      'slotsync.dashboard.pendingVerification',
      JSON.stringify({ email: 'a@b.c', email_verified: true }),
    );
    expect(readPendingVerification()).toBeNull();
  });
});
