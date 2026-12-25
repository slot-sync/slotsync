import { requestJson } from './api.js';
import { describeApiError } from './control.js';

/// 实例管理接口（issue #36，`/cp/v1/admin/**`，仅管理员可达）。
///
/// 与 `control.ts` 的 `account` 自助接口不同：这里操作的是其他用户与整个实例，
/// 不是调用者自己的 cid。所有列表都由服务端一次返回全部条目（管理员面板不分页）。

export interface AdminUser {
  user_id: string;
  email: string;
  created_at: string;
  is_admin: boolean;
  used_bytes: number;
  quota_bytes: number;
  quota_override_bytes: number | null;
  default_quota_bytes: number;
}

export interface AdminUsersResponse {
  users: AdminUser[];
  total: number;
}

export interface AdminCid {
  cid: string;
  used_bytes: number;
  quota_bytes: number;
  quota_override_bytes: number | null;
  default_quota_bytes: number;
}

export interface AdminCidsResponse {
  user_id: string;
  cids: AdminCid[];
  total: number;
}

export interface AdminSetting {
  key: string;
  value: number;
  default_value: number;
  overridden: boolean;
}

export interface AdminSettingsResponse {
  settings: AdminSetting[];
}

export interface AdminCalibrationCid {
  cid: string;
  bytes: number;
}

export interface AdminCalibrationUser {
  user_id: string;
  email: string;
  is_admin: boolean;
  used_bytes: number;
  previous_used_bytes: number;
  drift_bytes: number;
  cids: AdminCalibrationCid[];
}

export interface AdminCalibrationReport {
  id: string;
  created_at: string;
  requested_by: string;
  total_bytes: number;
  previous_total_bytes: number;
  drift_bytes: number;
  orphan_bytes: number;
  users: AdminCalibrationUser[];
  note: string;
}

export interface AdminCalibrationResponse {
  calibration: AdminCalibrationReport | null;
}

const adminPath = (suffix: string): string => `/cp/v1/admin${suffix}`;
const userPath = (userId: string): string => adminPath(`/users/${encodeURIComponent(userId)}`);

export function listAdminUsers(): Promise<AdminUsersResponse> {
  return requestJson<AdminUsersResponse>(adminPath('/users'));
}

export function setAdminRole(userId: string, admin: boolean): Promise<{ user_id: string; is_admin: boolean }> {
  return requestJson<{ user_id: string; is_admin: boolean }>(`${userPath(userId)}/role`, {
    method: 'PUT',
    body: { admin },
  });
}

/// `null` 表示清除个人覆盖、回落到实例默认用户配额；`0` 是合法上限（禁止继续写入）。
export function setUserQuota(userId: string, maxUserBytes: number | null): Promise<unknown> {
  return requestJson<unknown>(`${userPath(userId)}/quota`, {
    method: 'PUT',
    body: { max_user_bytes: maxUserBytes },
  });
}

export function listAdminUserCids(userId: string): Promise<AdminCidsResponse> {
  return requestJson<AdminCidsResponse>(`${userPath(userId)}/cids`);
}

export function setCidQuota(userId: string, cid: string, maxCidBytes: number | null): Promise<unknown> {
  return requestJson<unknown>(`${userPath(userId)}/cids/${encodeURIComponent(cid)}/quota`, {
    method: 'PUT',
    body: { max_cid_bytes: maxCidBytes },
  });
}

export function getAdminSettings(): Promise<AdminSettingsResponse> {
  return requestJson<AdminSettingsResponse>(adminPath('/settings'));
}

/// 只发送要改的键：数值写成覆盖，`null` 清除覆盖回到 yaml 默认。
export function updateAdminSettings(changes: Record<string, number | null>): Promise<AdminSettingsResponse> {
  return requestJson<AdminSettingsResponse>(adminPath('/settings'), { method: 'PUT', body: changes });
}

export function getAdminCalibration(): Promise<AdminCalibrationResponse> {
  return requestJson<AdminCalibrationResponse>(adminPath('/calibration'));
}

/// 手动触发一次从数据面真实存储字节的全量重算；结果由服务端持久化并返回。
export function runAdminCalibration(): Promise<AdminCalibrationReport> {
  return requestJson<AdminCalibrationReport>(adminPath('/calibration'), { method: 'POST' });
}

/// 前端也做与 service 相同的非负整数校验：空串不是 0，避免把「未填写」误存成限制。
export function parseQuotaInput(raw: string): { value: number | null; error: string | null } {
  const trimmed = raw.trim();
  if (trimmed.length === 0) return { value: null, error: '请输入非负整数（字节）。' };
  if (!/^\d+$/.test(trimmed)) return { value: null, error: '配额必须是非负整数（字节）。' };
  const value = Number(trimmed);
  if (!Number.isSafeInteger(value)) return { value: null, error: '配额数值过大。' };
  return { value, error: null };
}

const ADMIN_ERROR_MESSAGES: Record<string, string> = {
  'cannot remove or demote the last admin of this instance':
    '实例必须至少保留一位管理员，不能降级最后一位管理员。',
  'cid does not exist': '该用户没有这个 cid。',
  'user does not exist': '用户不存在，列表可能已过期，请刷新。',
  'settings body is required': '请求缺少参数。',
  'admin is required': '缺少管理员身份参数。',
};

/// 管理员操作的错误提示；通用 401/403/429 等回落到 control.ts 的说明。
export function describeAdminError(error: unknown): string {
  if (error instanceof Error) {
    const known = ADMIN_ERROR_MESSAGES[error.message];
    if (known) return known;
    if (error.message.startsWith('unknown setting:')) return `未知的实例参数：${error.message.slice('unknown setting:'.length).trim()}`;
    if (error.message.endsWith('must be a positive integer')) return '参数值必须是正整数。';
    if (error.message.endsWith('must be a non-negative integer or null')) return '配额必须是非负整数。';
  }
  return describeApiError(error);
}
