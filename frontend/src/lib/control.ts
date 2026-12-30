import { ApiError, requestJson } from './api.js';
import type { Page } from './paged.svelte.js';

/// 全量读取只保留给**聚合视图与 cid 选择器**（概览统计、空间下拉框），它们需要完整
/// 的 cid 集合而非逐行展示。tokens / sessions / clients / slots 四个列表页一律走
/// `fetchRange` 按需分页（#53），不再 `0:total` 全量拉取。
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

/// 单页读取：`start:end` 左闭右开，服务端排序不变。
async function fetchRange<T>(path: string, key: string, start: number, end: number): Promise<Page<T>> {
  const separator = path.includes('?') ? '&' : '?';
  const body = await requestJson<Record<string, unknown>>(`${path}${separator}start=${start}&end=${end}`);
  const raw = body[key];
  const items = Array.isArray(raw) ? (raw as T[]) : [];
  const total = typeof body.total === 'number' ? body.total : items.length;
  return { items, total };
}

const clientPath = (cid: string): string => `/cp/v1/clients/${encodeURIComponent(cid)}`;

export function listClients(): Promise<ClientSummary[]> {
  return fetchAll<ClientSummary>('/cp/v1/clients', 'clients');
}

export function listClientsPage(start: number, end: number): Promise<Page<ClientSummary>> {
  return fetchRange<ClientSummary>('/cp/v1/clients', 'clients', start, end);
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

export function listTokensPage(start: number, end: number): Promise<Page<TokenInfo>> {
  return fetchRange<TokenInfo>('/cp/v1/tokens', 'tokens', start, end);
}

export function revokeToken(id: string): Promise<void> {
  return requestJson<void>(`/cp/v1/tokens/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

export function listSessionsPage(start: number, end: number): Promise<Page<SessionInfo>> {
  return fetchRange<SessionInfo>('/cp/v1/sessions', 'sessions', start, end);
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
