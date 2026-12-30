import { describe, expect, it } from 'vitest';

import { DEFAULT_POLICY, mergePolicy } from '../src/policy-config.js';
import { validatePolicy } from '../src/policy-validate.js';

function validPolicy(): Record<string, unknown> {
  return structuredClone(DEFAULT_POLICY) as unknown as Record<string, unknown>;
}

describe('validatePolicy', () => {
  it('accepts the SDK default policy', () => {
    expect(() => validatePolicy(validPolicy())).not.toThrow();
  });

  it('accepts a policy carrying extra fields', () => {
    const policy = validPolicy();
    policy.extra = 'kept';
    (policy.retention as Record<string, unknown>).future_field = 42;

    expect(() => validatePolicy(policy)).not.toThrow();
  });

  it('does not range-check values the spec leaves open', () => {
    const policy = validPolicy();
    const retention = policy.retention as Record<string, unknown>;
    retention.top = -3;
    retention.min_age = -1;
    retention.window = '0h';

    expect(() => validatePolicy(policy)).not.toThrow();
  });

  it('accepts every supported duration unit', () => {
    for (const window of ['1s', '2min', '3h', '4d', '5w', '6mon', '7y']) {
      const policy = validPolicy();
      (policy.retention as Record<string, unknown>).window = window;
      expect(() => validatePolicy(policy)).not.toThrow();
    }
  });

  it('accepts an unknown positive-integer v with an envelope check only', () => {
    expect(() => validatePolicy({ v: 2, retention: {} })).not.toThrow();
    expect(() => validatePolicy({ v: 99, retention: { anything: 'goes' } })).not.toThrow();
  });

  it('rejects an unknown v whose retention is not an object', () => {
    expect(() => validatePolicy({ v: 2, retention: 'nope' })).toThrow(TypeError);
    expect(() => validatePolicy({ v: 2 })).toThrow(/policy\.retention/);
  });

  it.each<[string, unknown]>([
    ['missing', undefined],
    ['null', null],
    ['a string', '1'],
    ['a float', 1.5],
    ['zero', 0],
    ['negative', -1],
  ])('rejects v = %s', (_name, v) => {
    expect(() => validatePolicy({ ...validPolicy(), v })).toThrow(/policy\.v/);
  });

  it('rejects a non-object policy', () => {
    for (const policy of [null, undefined, 'policy', 1, []]) {
      expect(() => validatePolicy(policy)).toThrow(TypeError);
    }
  });

  it.each<[string, string, unknown]>([
    ['window', 'window', 1440],
    ['window', 'window', '4 hours'],
    ['window', 'window', '1ms'],
    ['window', 'window', 'h'],
    ['min_age', 'min_age', '14400000000'],
    ['min_age', 'min_age', 1.5],
    ['top', 'top', null],
    ['top', 'top', '5'],
    ['rank', 'rank', 'newest'],
    ['expire_checkpoint', 'expire_checkpoint', 'false'],
    ['rescan_reclaimed', 'rescan_reclaimed', 0],
  ])('rejects retention.%s = %s', (_name, field, value) => {
    const policy = validPolicy();
    (policy.retention as Record<string, unknown>)[field] = value;

    expect(() => validatePolicy(policy)).toThrow(new RegExp(`policy\\.retention\\.${field}`));
  });

  it('rejects a missing retention field', () => {
    const policy = validPolicy();
    delete (policy.retention as Record<string, unknown>).top;

    expect(() => validatePolicy(policy)).toThrow(/policy\.retention\.top/);
  });

  it('reports the first failing field only', () => {
    const policy = validPolicy();
    const retention = policy.retention as Record<string, unknown>;
    retention.window = 'bogus';
    retention.rank = 'bogus';

    expect(() => validatePolicy(policy)).toThrow(/policy\.retention\.window/);
    expect(() => validatePolicy(policy)).toThrow(/"policy\.retention\.window"/);
  });
});

describe('mergePolicy', () => {
  it('defaults v to the SDK default spec version', () => {
    expect(mergePolicy({ retention: { top: 2 } }).v).toBe(1);
  });

  it('keeps a caller-supplied spec version instead of forcing v1', () => {
    expect(mergePolicy({ v: 2, retention: {} } as never).v).toBe(2);
  });

  it('merges a full policy of a newer version without dropping its fields', () => {
    const merged = mergePolicy({
      v: 2,
      retention: { window: '2d', min_age: 0, top: 1 },
    } as never);

    expect(merged.v).toBe(2);
    expect(merged.retention.window).toBe('2d');
  });
});
