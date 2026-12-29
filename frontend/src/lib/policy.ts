import { DEFAULT_POLICY } from '@slot-sync/slotsyncjs';
import type { Policy } from '@slot-sync/slotsyncjs';
import { decodeBase64Url } from './target.js';

/// 策略窗口格式（backend `policy/Window`）：正整数 + 单位后缀。
const WINDOW_PATTERN = /^(\d+)(min|mon|[shdwy])$/;
const MAX_TOP = 2147483647;

export interface PolicyCheck {
  ok: boolean;
  errors: string[];
}

/// 校验策略 JSON，规则与后端 `policy/PolicySpecV1` 一致（服务端仍是最终裁判）。
export function validatePolicy(json: string): PolicyCheck {
  const errors: string[] = [];
  let parsed: unknown;
  try {
    parsed = JSON.parse(json);
  } catch (error) {
    return { ok: false, errors: [`策略不是合法 JSON：${(error as Error).message}`] };
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    return { ok: false, errors: ['策略必须是 JSON 对象。'] };
  }
  const policy = parsed as Record<string, unknown>;
  if (policy.v !== 1) errors.push('策略版本 v 必须为 1。');

  const retention = policy.retention;
  if (typeof retention !== 'object' || retention === null || Array.isArray(retention)) {
    errors.push('缺少 retention 对象。');
    return { ok: errors.length === 0, errors };
  }
  const fields = retention as Record<string, unknown>;

  if (typeof fields.window !== 'string') {
    errors.push('retention.window 必须是形如 1w / 30min / 12h 的时长字符串。');
  } else {
    const match = WINDOW_PATTERN.exec(fields.window.trim());
    if (!match || Number(match[1]) <= 0) {
      errors.push('retention.window 必须是形如 1w / 30min / 12h 的时长字符串。');
    }
  }
  if (!Number.isInteger(fields.min_age) || (fields.min_age as number) <= 0) {
    errors.push('retention.min_age 必须是正整数（微秒）。');
  }
  if (
    !Number.isInteger(fields.top) ||
    (fields.top as number) <= 0 ||
    (fields.top as number) > MAX_TOP
  ) {
    errors.push('retention.top 必须是正整数且不超过 2147483647。');
  }
  if (fields.rank !== 'age' && fields.rank !== 'recency') {
    errors.push('retention.rank 只能是 age 或 recency。');
  }
  if (typeof fields.expire_checkpoint !== 'boolean') {
    errors.push('retention.expire_checkpoint 必须是布尔值。');
  }
  if (typeof fields.rescan_reclaimed !== 'boolean') {
    errors.push('retention.rescan_reclaimed 必须是布尔值。');
  }
  return { ok: errors.length === 0, errors };
}

/// SDK 默认策略（与 `slotsyncjs` 的 `DEFAULT_POLICY` 同源）。
export function defaultPolicy(): Policy {
  return structuredClone(DEFAULT_POLICY);
}

export function defaultPolicyJson(): string {
  return JSON.stringify(defaultPolicy(), null, 2);
}

/// 尽力格式化策略 JSON；不是合法 JSON 时原样返回。
export function prettyPolicy(json: string): string {
  try {
    return JSON.stringify(JSON.parse(json), null, 2);
  } catch {
    return json;
  }
}

/// 策略编辑页预填链接的解析结果（URL 由 SDK `policy.editUrl()` 生成）。
export type PolicyPrefill =
  | { status: 'none' }
  | { status: 'invalid'; message: string }
  | { status: 'ready'; cid: string; policyJson: string };

/// 解析独立策略编辑页链接 `/policy?cid=<cid>&policy=<base64url(JSON)>`。
/// 旧的 `/dashboard?tab=spaces&cid=..&policy=..` 链接由 DashboardView 转发到 `/policy`。
/// 畸形 payload 不抛错：返回 invalid，由界面忽略并提示。
export function readPolicyPrefill(search: string): PolicyPrefill {
  const params = new URLSearchParams(search);
  const encoded = params.get('policy');
  if (encoded === null) return { status: 'none' };

  const cid = params.get('cid')?.trim() ?? '';
  if (!cid) {
    return { status: 'invalid', message: '策略预填链接缺少 cid 参数，已忽略。' };
  }
  const decoded = decodeBase64Url(encoded);
  if (decoded === null) {
    return { status: 'invalid', message: '策略预填参数无法解码，已忽略。' };
  }
  const check = validatePolicy(decoded);
  if (!check.ok) {
    return { status: 'invalid', message: `策略预填参数无效，已忽略：${check.errors.join(' ')}` };
  }
  return { status: 'ready', cid, policyJson: prettyPolicy(decoded) };
}
