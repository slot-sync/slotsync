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
 */
export function mergePolicy(config?: Policy | PolicyConfig): Policy {
  return {
    v: 1,
    retention: {
      ...DEFAULT_POLICY.retention,
      ...(config?.retention ?? {}),
    },
  };
}
