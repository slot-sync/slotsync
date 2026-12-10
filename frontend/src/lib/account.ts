import { ApiError, requestJson } from './api.js';

/// `/cp/v1/account/login` 与 `/register` 的返回值。
export interface AccountSummary {
  user_id: string;
}

/// `/cp/v1/account/me` 的返回值。
export interface Account extends AccountSummary {
  email: string;
  created_at: string;
}

export function login(email: string, password: string): Promise<AccountSummary> {
  return requestJson<AccountSummary>('/cp/v1/account/login', { body: { email, password } });
}

export function register(email: string, password: string): Promise<AccountSummary> {
  return requestJson<AccountSummary>('/cp/v1/account/register', { body: { email, password } });
}

export function logout(): Promise<void> {
  return requestJson<void>('/cp/v1/account/logout', { method: 'POST' });
}

export function fetchAccount(): Promise<Account> {
  return requestJson<Account>('/cp/v1/account/me');
}

/// 后端密码策略（backend `cp/account/AccountService`）。
export const MIN_PASSWORD_CHARS = 8;
export const MAX_PASSWORD_BYTES = 72;

/// 前端预校验：与服务端规则一致，服务端仍是最终裁判。
export function checkPassword(password: string): string | null {
  if (password.length < MIN_PASSWORD_CHARS) return `密码至少需要 ${MIN_PASSWORD_CHARS} 个字符。`;
  if (new TextEncoder().encode(password).length > MAX_PASSWORD_BYTES) {
    return `密码不能超过 ${MAX_PASSWORD_BYTES} 字节。`;
  }
  return null;
}

const ACCOUNT_ERROR_MESSAGES: Record<string, string> = {
  'email already registered': '该邮箱已注册，请直接登录。',
  'invalid email or password': '邮箱或密码不正确。',
  'password must be at least 8 characters': `密码至少需要 ${MIN_PASSWORD_CHARS} 个字符。`,
  'password must be at most 72 bytes': `密码不能超过 ${MAX_PASSWORD_BYTES} 字节。`,
};

/// 把后端错误翻译成中文提示；未知错误回落到后端 message。
export function describeAccountError(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return error instanceof Error ? error.message : '请求失败，请稍后再试。';
  }
  const known = ACCOUNT_ERROR_MESSAGES[error.message];
  if (known) return known;
  if (error.code === 'conflict') return '该邮箱已注册，请直接登录。';
  if (error.code === 'unauthorized') return '邮箱或密码不正确。';
  return error.message || '请求失败，请稍后再试。';
}
