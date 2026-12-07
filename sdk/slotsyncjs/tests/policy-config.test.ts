import { describe, expect, it } from 'vitest';
import { DEFAULT_POLICY, mergePolicy } from '../src/policy-config.js';

describe('mergePolicy', () => {
  it('returns the built-in defaults when no override is supplied', () => {
    expect(mergePolicy()).toEqual(DEFAULT_POLICY);
  });

  it('shallow-merges retention fields and keeps unspecified defaults', () => {
    const merged = mergePolicy({ retention: { window: '4h', top: 2 } });

    expect(merged.retention.window).toBe('4h');
    expect(merged.retention.top).toBe(2);
    expect(merged.retention.min_age).toBe(DEFAULT_POLICY.retention.min_age);
    expect(merged.retention.rank).toBe(DEFAULT_POLICY.retention.rank);
  });

  it('does not mutate the defaults', () => {
    const before = structuredClone(DEFAULT_POLICY);
    mergePolicy({ retention: { window: '1d' } });
    expect(DEFAULT_POLICY).toEqual(before);
  });
});
