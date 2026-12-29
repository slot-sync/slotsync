import { describe, expect, it } from 'vitest';
import { DEFAULT_POLICY, SlotSyncError, policyEditUrl } from '../src/index.js';
import type { Policy, PolicyConfig } from '../src/index.js';

function decodePolicy(encoded: string): unknown {
  const normalized = encoded.replace(/-/g, '+').replace(/_/g, '/');
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
  const decoded = new TextDecoder().decode(
    Uint8Array.from(atob(padded), (char) => char.charCodeAt(0)),
  );
  return JSON.parse(decoded);
}

function captureError(fn: () => unknown): SlotSyncError {
  try {
    fn();
  } catch (error) {
    return error as SlotSyncError;
  }
  throw new Error('Expected the call to throw');
}

describe('policyEditUrl', () => {
  it('builds a WebUI policy edit URL from a complete Policy', () => {
    const policy: Policy = {
      v: 1,
      retention: {
        window: '4h',
        min_age: 7200000000,
        top: 2,
        rank: 'recency',
        expire_checkpoint: true,
        rescan_reclaimed: true,
      },
    };

    const url = new URL(
      policyEditUrl({ gatewayUrl: 'https://api.test/gateway/', cid: 'team-1', policy }),
    );

    expect(url.origin).toBe('https://api.test');
    expect(url.pathname).toBe('/gateway/dashboard');
    expect(url.searchParams.get('tab')).toBe('spaces');
    expect(url.searchParams.get('cid')).toBe('team-1');
    const encoded = url.searchParams.get('policy') ?? '';
    expect(encoded).toMatch(/^[A-Za-z0-9_-]+$/);
    expect(decodePolicy(encoded)).toEqual(policy);
  });

  it('merges a PolicyConfig override with the built-in defaults without mutating them', () => {
    const before = structuredClone(DEFAULT_POLICY);
    const override: PolicyConfig = { retention: { window: '2h', top: 9 } };

    const url = new URL(
      policyEditUrl({ gatewayUrl: 'https://api.test', cid: 'cid', policy: override }),
    );

    expect(url.pathname).toBe('/dashboard');
    const encoded = url.searchParams.get('policy') ?? '';
    expect(decodePolicy(encoded)).toEqual({
      ...DEFAULT_POLICY,
      retention: { ...DEFAULT_POLICY.retention, window: '2h', top: 9 },
    });
    expect(DEFAULT_POLICY).toEqual(before);
    expect(override).toEqual({ retention: { window: '2h', top: 9 } });
  });

  it('works without browser globals', () => {
    expect(globalThis.window).toBeUndefined();

    expect(() =>
      policyEditUrl({ gatewayUrl: 'https://api.test', cid: 'cid', policy: DEFAULT_POLICY }),
    ).not.toThrow();
  });

  it('rejects an invalid gatewayUrl and an empty cid with invalid_options', () => {
    const invalidUrl = captureError(() =>
      policyEditUrl({ gatewayUrl: 'not a url', cid: 'cid', policy: {} }),
    );
    expect(invalidUrl).toBeInstanceOf(SlotSyncError);
    expect(invalidUrl.code).toBe('invalid_options');

    const emptyCid = captureError(() =>
      policyEditUrl({ gatewayUrl: 'https://api.test', cid: '', policy: {} }),
    );
    expect(emptyCid).toBeInstanceOf(SlotSyncError);
    expect(emptyCid.code).toBe('invalid_options');
  });
});
