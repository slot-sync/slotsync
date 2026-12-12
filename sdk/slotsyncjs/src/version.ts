/**
 * A version is `(incarnation, version)`, not just a number.
 *
 * Versions restart at 1 whenever a slot is deleted and recreated in a fresh
 * incarnation (issue #12), so a bare number cannot tell "same value" from
 * "rebuilt slot that happens to be at version 1 again". The data plane returns
 * both numbers in responses and uses `"<incarnation>:<version>"` for ETags and
 * the `X-*-Version` headers.
 */
export interface VersionRef {
  incarnation: number;
  version: number;
}

export const ZERO_VERSION: VersionRef = { incarnation: 0, version: 0 };

/** Wire token for ETag / `X-*-Version`: `"<incarnation>:<version>"`. */
export function versionToken(ref: VersionRef): string {
  return `${ref.incarnation}:${ref.version}`;
}

/**
 * Parse an ETag-like value. Handles quoted / weak ETags and the pre-#12 numeric
 * form (treated as incarnation 0) so a mixed-version deployment still works.
 */
export function parseVersionToken(raw: string | null | undefined): VersionRef {
  if (!raw) return { ...ZERO_VERSION };
  const normalized = raw
    .trim()
    .replace(/^W\//, '')
    .replace(/^"|"$/g, '');
  const separator = normalized.indexOf(':');
  if (separator < 0) {
    const version = Number(normalized);
    return Number.isFinite(version)
      ? { incarnation: 0, version }
      : { ...ZERO_VERSION };
  }
  const incarnation = Number(normalized.slice(0, separator));
  const version = Number(normalized.slice(separator + 1));
  if (!Number.isFinite(incarnation) || !Number.isFinite(version)) {
    return { ...ZERO_VERSION };
  }
  return { incarnation, version };
}

export function versionEquals(left: VersionRef, right: VersionRef): boolean {
  return left.incarnation === right.incarnation && left.version === right.version;
}

/** `(incarnation, version)` lexicographic order. */
export function compareVersions(left: VersionRef, right: VersionRef): number {
  if (left.incarnation !== right.incarnation) {
    return left.incarnation < right.incarnation ? -1 : 1;
  }
  return left.version === right.version ? 0 : left.version < right.version ? -1 : 1;
}
