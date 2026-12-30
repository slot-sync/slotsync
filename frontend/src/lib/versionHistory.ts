import { ApiError, requestBytes, requestJson } from './api.js';
import { describeApiError } from './control.js';

/// `GET .../versions` 返回的单个版本元数据（不包含内容）。
export interface SlotVersion {
  version: number;
  incarnation: number;
  created_at: string;
  size: number;
  is_checkpoint: boolean;
  content_available: boolean;
  actor_id?: string | null;
  sha256?: string | null;
}

export interface VersionPage {
  versions: SlotVersion[];
  total: number;
}

/// `start`/`end` 是升序版本列表上的半开区间 `[start, end)`。
export interface VersionRange {
  start: number;
  end: number;
}

/// `GET .../versions/{v}/star` 返回的星形依赖关系。
export interface VersionStar {
  base: number;
  patches: number[];
}

/// 当前已加载版本的摘要统计。
export interface VersionSummary {
  checkpoints: number;
  deltas: number;
  reclaimed: number;
  available: number;
  maxSize: number;
}

export const VERSION_PAGE_SIZE = 20;

function versionsPath(cid: string, sid: string): string {
  return `/cp/v1/clients/${encodeURIComponent(cid)}/slots/${encodeURIComponent(sid)}/versions`;
}

/// 不传 range 时只取 total（协议允许的空列表探测），不会拉取全部版本。
export function listSlotVersions(
  cid: string,
  sid: string,
  range?: VersionRange,
): Promise<VersionPage> {
  const query = range ? `?start=${range.start}&end=${range.end}` : '';
  return requestJson<VersionPage>(`${versionsPath(cid, sid)}${query}`);
}

/// 读取某个版本的原始字节；410 表示内容已被回收，404 表示版本不存在。
export function getSlotVersionValue(cid: string, sid: string, version: number): Promise<Uint8Array> {
  return requestBytes(`${versionsPath(cid, sid)}/${version}`);
}

/// 只删除指定版本这一行（不会连带删除同基线的增量版本）。
export function deleteSlotVersion(cid: string, sid: string, version: number): Promise<void> {
  return requestJson<void>(`${versionsPath(cid, sid)}/${version}?recursion=false`, {
    method: 'DELETE',
  });
}

/// 查询某个版本的星形依赖（所属 checkpoint 与依赖它的 delta 版本列表）。
export function getSlotVersionStar(
  cid: string,
  sid: string,
  version: number,
): Promise<VersionStar> {
  return requestJson<VersionStar>(`${versionsPath(cid, sid)}/${version}/star`);
}

function normalizedPageSize(pageSize: number): number {
  return Math.max(1, Math.floor(pageSize));
}

/// 最新一页在升序列表中的 offset 窗口。
export function newestVersionWindow(
  total: number,
  pageSize = VERSION_PAGE_SIZE,
): VersionRange | null {
  if (!Number.isFinite(total) || total <= 0) return null;
  const end = Math.floor(total);
  return { start: Math.max(0, end - normalizedPageSize(pageSize)), end };
}

/// 已加载窗口之前的一页（更旧的版本）。
export function olderVersionWindow(
  windowStart: number,
  pageSize = VERSION_PAGE_SIZE,
): VersionRange | null {
  if (!Number.isFinite(windowStart) || windowStart <= 0) return null;
  const end = Math.floor(windowStart);
  return { start: Math.max(0, end - normalizedPageSize(pageSize)), end };
}

/// 已加载窗口之后的一页（更新的版本，例如其他客户端刚写入的版本）。
export function newerVersionWindow(
  windowEnd: number,
  total: number,
  pageSize = VERSION_PAGE_SIZE,
): VersionRange | null {
  if (!Number.isFinite(windowEnd) || !Number.isFinite(total) || windowEnd >= total) return null;
  const start = Math.max(0, Math.floor(windowEnd));
  const end = Math.min(Math.floor(total), start + normalizedPageSize(pageSize));
  if (end <= start) return null;
  return { start, end };
}

/// 协议按 version 升序返回；展示时反转为最新在前。
export function newestFirst(versions: readonly SlotVersion[]): SlotVersion[] {
  return [...versions].reverse();
}

/// 合并分页结果（按 version 去重），始终保持最新在前。
export function mergeVersionPages(
  current: readonly SlotVersion[],
  incoming: readonly SlotVersion[],
): SlotVersion[] {
  const byVersion = new Map<number, SlotVersion>();
  for (const version of current) byVersion.set(version.version, version);
  for (const version of incoming) byVersion.set(version.version, version);
  return [...byVersion.values()].sort((left, right) => right.version - left.version);
}

/// 统计当前已加载窗口中的检查点、增量、可用与已回收数量以及最大体积。
export function summarizeVersions(versions: readonly SlotVersion[]): VersionSummary {
  let checkpoints = 0;
  let deltas = 0;
  let reclaimed = 0;
  let available = 0;
  let maxSize = 0;
  for (const entry of versions) {
    if (entry.is_checkpoint) checkpoints += 1;
    else deltas += 1;
    if (entry.content_available) available += 1;
    else reclaimed += 1;
    if (Number.isFinite(entry.size) && entry.size > maxSize) maxSize = entry.size;
  }
  return { checkpoints, deltas, reclaimed, available, maxSize };
}

/// 计算相对时间标签（如「刚刚」「5 分钟前」「3 天前」），用于时间轴左侧速览。
export function formatRelativeTime(value: string | null | undefined, nowMs = Date.now()): string {
  if (!value) return '—';
  const parsed = Date.parse(value);
  if (Number.isNaN(parsed)) return '—';
  const diffSec = Math.floor((nowMs - parsed) / 1000);
  if (diffSec < 0) return '刚刚';
  if (diffSec < 45) return '刚刚';
  if (diffSec < 3600) return `${Math.max(1, Math.floor(diffSec / 60))} 分钟前`;
  if (diffSec < 86_400) return `${Math.floor(diffSec / 3600)} 小时前`;
  if (diffSec < 86_400 * 30) return `${Math.floor(diffSec / 86_400)} 天前`;
  if (diffSec < 86_400 * 365) return `${Math.floor(diffSec / (86_400 * 30))} 个月前`;
  return `${Math.floor(diffSec / (86_400 * 365))} 年前`;
}

/// 版本相关错误的中文文案；410（已回收）是预期状态而非异常。
export function describeVersionError(cause: unknown): string {
  if (cause instanceof ApiError) {
    if (cause.status === 410) return '该版本内容已被回收，无法恢复。';
    if (cause.status === 404) return '版本或槽位不存在，可能已被删除。';
  }
  return describeApiError(cause);
}
