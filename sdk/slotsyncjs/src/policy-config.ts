import type { Policy, PolicyConfig } from './types.js';

/** Spec example values; applications override them per section. */
export const DEFAULT_POLICY: Policy = {
  v: 1,
  retention: {
    window: '1w',
    min_age: 14400000000,
    top: 5,
    rank: 'age',
    expire_checkpoint: false,
    rescan_reclaimed: false,
  },
};

/**
 * Merge application policy overrides into the SDK defaults. Each section is
 * shallow-merged; arrays (when a section gains one) replace wholesale.
 *
 * `v` is carried through from the caller when supplied, so an application can
 * target a policy spec version newer than the SDK's default; a caller that
 * mentions no `v` gets `DEFAULT_POLICY.v`. The result may still be invalid (a
 * passed `retention` field can have the wrong type or value) — `validatePolicy()`
 * is what rejects it, at construction.
 */
export function mergePolicy(config?: Policy | PolicyConfig): Policy {
  const overrides = (config ?? {}) as Partial<Policy> & PolicyConfig;
  return {
    v: overrides.v ?? DEFAULT_POLICY.v,
    retention: {
      ...DEFAULT_POLICY.retention,
      ...(overrides.retention ?? {}),
    },
  } as Policy;
}
