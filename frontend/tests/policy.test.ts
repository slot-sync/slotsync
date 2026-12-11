import { describe, expect, it } from 'vitest';
import { defaultPolicyJson, prettyPolicy, validatePolicy } from '../src/lib/policy.js';

describe('validatePolicy', () => {
  it('接受 SDK 默认策略', () => {
    const result = validatePolicy(defaultPolicyJson());
    expect(result.ok).toBe(true);
    expect(result.errors).toEqual([]);
  });

  it('拒绝非 JSON', () => {
    const result = validatePolicy('{');
    expect(result.ok).toBe(false);
    expect(result.errors.length).toBe(1);
  });

  it('拒绝非对象', () => {
    expect(validatePolicy('[]').ok).toBe(false);
    expect(validatePolicy('"x"').ok).toBe(false);
  });

  it('要求 v 为 1', () => {
    const result = validatePolicy(JSON.stringify({ v: 2, retention: {} }));
    expect(result.ok).toBe(false);
    expect(result.errors.join()).toContain('v');
  });

  it('要求 retention 对象', () => {
    const result = validatePolicy(JSON.stringify({ v: 1 }));
    expect(result.ok).toBe(false);
    expect(result.errors.join()).toContain('retention');
  });

  it('校验窗口格式与正整数要求', () => {
    const base = {
      v: 1,
      retention: {
        window: '1w',
        min_age: 1,
        top: 5,
        rank: 'age',
        expire_checkpoint: false,
        rescan_reclaimed: false,
      },
    };
    expect(validatePolicy(JSON.stringify(base)).ok).toBe(true);
    expect(validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, window: '1x' } })).ok).toBe(false);
    expect(validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, window: '0w' } })).ok).toBe(false);
    expect(validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, min_age: 0 } })).ok).toBe(false);
    expect(validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, top: 0 } })).ok).toBe(false);
    expect(validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, rank: 'size' } })).ok).toBe(false);
    expect(
      validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, expire_checkpoint: 'no' } })).ok,
    ).toBe(false);
    expect(
      validatePolicy(JSON.stringify({ ...base, retention: { ...base.retention, rescan_reclaimed: 'no' } })).ok,
    ).toBe(false);
  });
});

describe('prettyPolicy', () => {
  it('格式化合法 JSON', () => {
    expect(prettyPolicy('{"v":1}')).toBe('{\n  "v": 1\n}');
  });

  it('原样返回非法 JSON', () => {
    expect(prettyPolicy('not json')).toBe('not json');
  });
});
