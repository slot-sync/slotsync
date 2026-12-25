import { ApiError, requestJson } from './api.js';

/// `/cp/v1/account/login` 与 `/register` 的返回值。
///
/// `is_admin` 来自控制面数据库的管理员位：仅用于显示管理入口，真正的权限由后端
/// `/cp/v1/admin/**` 的实时校验强制（见 issue #36）。
export interface AccountSummary {
  user_id: string;
  email_verified: boolean;
  is_admin: boolean;
}

/// `/cp/v1/account/me` 的返回值。
export interface Account extends AccountSummary {
  email: string;
  created_at: string;
  totp_enabled: boolean;
}

/// 登录响应里只有 `email_verified` 而没有邮箱；把登录页输入的邮箱与验证状态带到
/// 控制台，这样 `/cp/v1/account/me` 因待验证返回 403 时仍能渲染验证模态。
export interface PendingVerification {
  email: string;
  email_verified: false;
}

const PENDING_VERIFICATION_KEY = 'slotsync.dashboard.pendingVerification';

function sessionStore(): Storage | null {
  try {
    return typeof sessionStorage === 'undefined' ? null : sessionStorage;
  } catch {
    return null;
  }
}

/// 记录/清除待验证账号的登录提示。已验证的账号不需要保存。
export function rememberPendingVerification(email: string, emailVerified: boolean): void {
  const store = sessionStore();
  if (!store) return;
  try {
    if (emailVerified) {
      store.removeItem(PENDING_VERIFICATION_KEY);
      return;
    }
    const hint: PendingVerification = { email, email_verified: false };
    store.setItem(PENDING_VERIFICATION_KEY, JSON.stringify(hint));
  } catch {
    // sessionStorage 不可用（隐私模式/配额满）时退回普通 fetchAccount 流程。
  }
}

export function readPendingVerification(): PendingVerification | null {
  const store = sessionStore();
  if (!store) return null;
  try {
    const raw = store.getItem(PENDING_VERIFICATION_KEY);
    if (!raw) return null;
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== 'object' || parsed === null) return null;
    const hint = parsed as { email?: unknown; email_verified?: unknown };
    if (typeof hint.email !== 'string' || hint.email_verified !== false) return null;
    return { email: hint.email, email_verified: false };
  } catch {
    return null;
  }
}

export function clearPendingVerification(): void {
  const store = sessionStore();
  if (!store) return;
  try {
    store.removeItem(PENDING_VERIFICATION_KEY);
  } catch {
    // 忽略存储异常。
  }
}

export function login(email: string, password: string, totpCode?: string): Promise<AccountSummary> {
  const body: Record<string, string> = { email, password };
  if (totpCode) body.totp_code = totpCode;
  return requestJson<AccountSummary>('/cp/v1/account/login', { body });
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

export function verifyEmail(token: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/verify-email', { body: { token } });
}

export function resendVerification(email: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/verify-email/resend', { body: { email } });
}

export function requestPasswordReset(email: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/password-reset', { body: { email } });
}

export function confirmPasswordReset(token: string, newPassword: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/password-reset/confirm', {
    body: { token, new_password: newPassword },
  });
}

export function requestEmailChange(newEmail: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/email-change', { body: { new_email: newEmail } });
}

export function confirmEmailChange(token: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/email-change/confirm', { body: { token } });
}

/// 两步验证注册结果：密钥与 otpauth:// URI（供手动输入或二维码生成）。
export interface TotpEnrollment {
  secret: string;
  otpauth_uri: string;
}

export function enrollTotp(): Promise<TotpEnrollment> {
  return requestJson<TotpEnrollment>('/cp/v1/account/totp/enroll', { method: 'POST' });
}

export function activateTotp(code: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/totp/activate', { body: { code } });
}

export function disableTotp(password: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/totp/disable', { body: { password } });
}

export function changePassword(oldPassword: string, newPassword: string): Promise<void> {
  return requestJson<void>('/cp/v1/account/password', {
    method: 'PUT',
    body: { old_password: oldPassword, new_password: newPassword },
  });
}

export function deleteAccount(password: string): Promise<void> {
  return requestJson<void>('/cp/v1/account', { method: 'DELETE', body: { password } });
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
  'account no longer exists': '账号不存在或已失效，请重新登录。',
  'password must be at least 8 characters': `密码至少需要 ${MIN_PASSWORD_CHARS} 个字符。`,
  'password must be at most 72 bytes': `密码不能超过 ${MAX_PASSWORD_BYTES} 字节。`,
  'email is required': '邮箱不能为空。',
  'invalid email address': '邮箱格式不正确。',
  'invalid or expired token': '链接无效或已过期。',
  'invalid token for this action': '链接无效或已过期。',
  'token expired': '链接已过期，请重新获取。',
  'token already used': '链接已被使用。',
  'token is required': '缺少验证令牌。',
  'email verification is not required': '邮箱已经验证过了。',
  'two-factor code is required for this account': '该账号已开启两步验证，请输入动态码。',
  'invalid two-factor code': '动态码不正确。',
  'start two-factor enrollment first': '请先开始两步验证登记。',
  'password is incorrect': '密码不正确。',
  'old password is incorrect': '当前密码不正确。',
  'new address is the same as the current one': '新邮箱不能与当前邮箱相同。',
  'verification mail resend limit reached; try again later': '验证邮件发送过于频繁，请稍后再试。',
  'two-factor code is required': '该账号已开启两步验证，请输入动态码。',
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
  if (error.code === 'forbidden') return error.message || '当前会话无权执行此操作。';
  if (error.code === 'login_locked') return '登录尝试次数过多，请稍后再试或联系运维解锁。';
  if (error.code === 'totp_required') return '该账号已开启两步验证，请输入动态码。';
  if (error.code === 'email_verification_required') return '请先验证邮箱后再继续。';
  if (error.code === 'rate_limited' || error.code === 'too_many_requests') {
    return '请求过于频繁，请稍后再试。';
  }
  if (error.code === 'mail_unavailable') return '邮件发送失败，请稍后重试。';
  return error.message || '请求失败，请稍后再试。';
}
