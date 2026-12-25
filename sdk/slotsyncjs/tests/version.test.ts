import { describe, expect, it } from 'vitest';

import {
  compareVersions,
  parseVersionToken,
  versionEquals,
  versionToken,
} from '../src/version.js';

describe('VersionRef', () => {
  it('round-trips the incarnation:version token', () => {
    const ref = { incarnation: 7, version: 1 };
    expect(versionToken(ref)).toBe('7:1');
    expect(parseVersionToken('7:1')).toEqual(ref);
  });

  it('parses quoted and weak ETags', () => {
    expect(parseVersionToken('"7:1"')).toEqual({ incarnation: 7, version: 1 });
    expect(parseVersionToken('W/"7:1"')).toEqual({ incarnation: 7, version: 1 });
  });

  it('accepts the legacy numeric ETag as incarnation 0', () => {
    expect(parseVersionToken('4')).toEqual({ incarnation: 0, version: 4 });
    expect(parseVersionToken(null)).toEqual({ incarnation: 0, version: 0 });
  });

  it('orders by incarnation then version', () => {
    expect(compareVersions({ incarnation: 1, version: 9 }, { incarnation: 2, version: 1 })).toBe(-1);
    expect(compareVersions({ incarnation: 2, version: 1 }, { incarnation: 2, version: 2 })).toBe(-1);
    expect(compareVersions({ incarnation: 2, version: 2 }, { incarnation: 2, version: 2 })).toBe(0);
    expect(versionEquals({ incarnation: 2, version: 2 }, { incarnation: 2, version: 2 })).toBe(true);
    expect(versionEquals({ incarnation: 1, version: 2 }, { incarnation: 2, version: 2 })).toBe(false);
  });

  it('reports positive ordering for greater versions', () => {
    expect(compareVersions({ incarnation: 2, version: 0 }, { incarnation: 1, version: 9 })).toBe(1);
    expect(compareVersions({ incarnation: 2, version: 3 }, { incarnation: 2, version: 2 })).toBe(1);
  });

  it('trims whitespace and treats an empty token as the zero version', () => {
    expect(parseVersionToken('  W/"3:9"  ')).toEqual({ incarnation: 3, version: 9 });
    expect(parseVersionToken('')).toEqual({ incarnation: 0, version: 0 });
    expect(parseVersionToken(undefined)).toEqual({ incarnation: 0, version: 0 });
  });

  it('falls back to the zero version for malformed tokens', () => {
    expect(parseVersionToken('x:1')).toEqual({ incarnation: 0, version: 0 });
    expect(parseVersionToken('1:x')).toEqual({ incarnation: 0, version: 0 });
    expect(parseVersionToken('not-a-number')).toEqual({ incarnation: 0, version: 0 });
  });

  it('returns a fresh zero version object each time', () => {
    const first = parseVersionToken(null);
    first.version = 99;
    expect(parseVersionToken(null)).toEqual({ incarnation: 0, version: 0 });
  });
});
