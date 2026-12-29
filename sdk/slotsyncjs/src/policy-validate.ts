import type { Policy } from './types.js';

/** Duration grammar of `retention.window` (policy-spec-v1.md §1). */
const DURATION = /^\d+(?:s|min|h|d|w|mon|y)$/;

const RANKS = new Set(['age', 'recency']);

function describe(value: unknown): string {
  if (value === undefined) return 'undefined';
  if (typeof value === 'string') return JSON.stringify(value);
  if (typeof value === 'number' || typeof value === 'boolean' || value === null) {
    return String(value);
  }
  return Array.isArray(value) ? 'an array' : typeof value;
}

/**
 * Native `TypeError`, deliberately outside the `SlotSyncError` hierarchy: a
 * bad policy is a programming error in the caller, not a runtime failure the
 * application is expected to handle.
 */
function reject(path: string, expected: string, actual: unknown): never {
  throw new TypeError(`Invalid policy: "${path}" ${expected} (got ${describe(actual)}).`);
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isInteger(value: unknown): value is number {
  return typeof value === 'number' && Number.isInteger(value);
}

/**
 * Validate a policy at construction time so a bad value fails at
 * `createSlotSync()` instead of on the WebUI consent page as an opaque `400`.
 *
 * Rules kept deliberately loose where the spec is silent: only the JSON shape
 * the spec defines is checked. Extra fields are allowed, and numeric fields are
 * not range-checked beyond being integers, so the SDK never rejects a policy
 * the server accepts (`policy-spec-v1.md` §3).
 *
 * A `v` with no spec definition yet is only shape-checked (envelope: positive
 * integer `v`, object `retention`); field names and value types of a future
 * version are not known here.
 */
export function validatePolicy(policy: unknown): asserts policy is Policy {
  if (!isRecord(policy)) reject('policy', 'must be an object', policy);

  const { v } = policy;
  if (!isInteger(v) || v < 1) reject('policy.v', 'must be a positive integer', v);

  const { retention } = policy;
  if (!isRecord(retention)) reject('policy.retention', 'must be an object', retention);

  // No spec definition for this version: check the envelope only.
  if (v !== 1) return;

  if (typeof retention.window !== 'string' || !DURATION.test(retention.window)) {
    reject('policy.retention.window', 'must be a duration such as "4h" or "1w"', retention.window);
  }
  if (!isInteger(retention.min_age)) {
    reject('policy.retention.min_age', 'must be an integer (µs)', retention.min_age);
  }
  if (!isInteger(retention.top)) reject('policy.retention.top', 'must be an integer', retention.top);
  if (typeof retention.rank !== 'string' || !RANKS.has(retention.rank)) {
    reject('policy.retention.rank', 'must be "age" or "recency"', retention.rank);
  }
  if (typeof retention.expire_checkpoint !== 'boolean') {
    reject('policy.retention.expire_checkpoint', 'must be a boolean', retention.expire_checkpoint);
  }
  if (typeof retention.rescan_reclaimed !== 'boolean') {
    reject('policy.retention.rescan_reclaimed', 'must be a boolean', retention.rescan_reclaimed);
  }
}
