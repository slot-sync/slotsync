import { ApiError, requestJson } from './api.js';

/// 控制面列表统一先取 total，再一次性拉取全部条目（WebUI 不分页）。
async function fetchAll<T>(path: string, key: string): Promise<T[]> {
  const first = await requestJson<Record<string, unknown>>(path);
  const total = typeof first.total === 'number' ? first.total : 0;
  const initial = first[key];
  if (total <= 0) return [];
  if (Array.isArray(initial) && initial.length >= total) return initial as T[];
  const separator = path.includes('?') ? '&' : '?';
  const all = await requestJson<Record<string, unknown>>(`${path}${separator}start=0&end=${total}`);
  const items = all[key];
  return Array.isArray(items) ? (items as T[]) : [];
}

export interface ClientSummary {
  cid: string;
  slot_count: number;
  total_bytes: number;
}

export interface SlotMeta {
  sid: string;
  version: number;
  size: number;
  updated_at: string;
}

export interface Usage {
  used_bytes: number;
  quota_bytes: number;
}

export interface HeatmapDay {
  date: string;
  count: number;
}

export interface TokenInfo {
  id: string;
  created_at: string;
  last_used_at: string | null;
  label: string | null;
  scopes: string[];
}

export interface SessionInfo {
  id: string;
  created_at: string;
  last_used_at: string | null;
  user_agent: string | null;
}

export interface PasskeyInfo {
  credential_id: string;
  label: string | null;
  created_at: string;
}

const clientPath = (cid: string): string => `/cp/v1/clients/${encodeURIComponent(cid)}`;

export function listClients(): Promise<ClientSummary[]> {
  return fetchAll<ClientSummary>('/cp/v1/clients', 'clients');
}

export function createClient(cid: string, policy: unknown): Promise<void> {
  return requestJson<void>('/cp/v1/clients', { body: { cid, policy } });
}

export function deleteClient(cid: string): Promise<void> {
  return requestJson<void>(clientPath(cid), { method: 'DELETE' });
}

export function getClientPolicy(cid: string): Promise<unknown> {
  return requestJson<unknown>(`${clientPath(cid)}/policy`);
}

export function putClientPolicy(cid: string, policy: unknown): Promise<void> {
  return requestJson<void>(`${clientPath(cid)}/policy`, { method: 'PUT', body: policy });
}

export function listSlots(cid: string): Promise<SlotMeta[]> {
  return fetchAll<SlotMeta>(`${clientPath(cid)}/slots`, 'slots');
}

export function getUsage(): Promise<Usage> {
  return requestJson<Usage>('/cp/v1/usage');
}

export function getHeatmap(cid?: string): Promise<HeatmapDay[]> {
  const suffix = cid ? `?cid=${encodeURIComponent(cid)}` : '';
  return requestJson<{ days: HeatmapDay[] }>(`/cp/v1/heatmap${suffix}`).then((body) => body.days ?? []);
}

export function listTokens(): Promise<TokenInfo[]> {
  return fetchAll<TokenInfo>('/cp/v1/tokens', 'tokens');
}

export function revokeToken(id: string): Promise<void> {
  return requestJson<void>(`/cp/v1/tokens/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

export function listSessions(): Promise<SessionInfo[]> {
  return fetchAll<SessionInfo>('/cp/v1/sessions', 'sessions');
}

export function revokeSession(id: string): Promise<void> {
  return requestJson<void>(`/cp/v1/sessions/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

export function listPasskeys(): Promise<PasskeyInfo[]> {
  return requestJson<PasskeyInfo[]>('/cp/v1/account/passkeys');
}

export function deletePasskey(credentialId: string): Promise<void> {
  return requestJson<void>(`/cp/v1/account/passkeys/${encodeURIComponent(credentialId)}`, {
    method: 'DELETE',
  });
}

export function describeApiError(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status === 401) return '登录已失效，请重新登录。';
    if (error.code === 'email_verification_required') return '请先验证邮箱后再继续。';
    if (error.status === 403) return '没有执行该操作的权限。';
    if (error.code === 'rate_limited' || error.status === 429) return '操作过于频繁，请稍后再试。';
    if (error.message) return error.message;
    if (error.status === 404) return '请求的资源不存在。';
    if (error.status === 409) return '资源状态冲突，请刷新后重试。';
    return `请求失败（HTTP ${error.status}）。`;
  }
  if (error instanceof Error && error.message) return error.message;
  return '请求失败，请稍后重试。';
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const exponent = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)), units.length - 1);
  const value = bytes / 1024 ** exponent;
  const digits = exponent === 0 || value >= 100 ? 0 : value >= 10 ? 1 : 2;
  return `${value.toFixed(digits)} ${units[exponent]}`;
}

export function formatDateTime(value: string | null | undefined): string {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  return date.toLocaleString('zh-CN', { hour12: false });
}

export function shortId(value: string, visible = 8): string {
  return value.length <= visible ? value : `${value.slice(0, visible)}…`;
}
