import { SlotSyncError } from './errors.js';
import { mergePolicy } from './policy-config.js';
import type { Policy, PolicyConfig } from './types.js';

/** Explicit inputs for the stateless WebUI policy-editor URL builder. */
export interface PolicyEditUrlOptions {
  /** Absolute gateway URL (including any path prefix; trailing slashes are ignored). */
  gatewayUrl: string;
  /** Client namespace. */
  cid: string;
  /** Complete policy, or overrides merged with `DEFAULT_POLICY`. */
  policy: Policy | PolicyConfig;
}

function base64Url(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** Encode a complete policy for the `policy` query/extension parameter. */
export function encodePolicy(policy: Policy): string {
  return base64Url(new TextEncoder().encode(JSON.stringify(policy)));
}

/**
 * Build a WebUI policy-editor prefill URL without creating a SlotSync
 * instance. Pure: it reads no runtime state and performs no I/O.
 *
 * The returned URL matches `sync.policy.editUrl()` for the same gateway URL,
 * cid, and policy. A complete `Policy` or a `PolicyConfig` override merged
 * with `DEFAULT_POLICY` is accepted.
 */
export function policyEditUrl(options: PolicyEditUrlOptions): string {
  const { gatewayUrl, cid } = options;

  if (typeof cid !== 'string' || cid.length === 0) {
    throw new SlotSyncError('cid is required.', { code: 'invalid_options' });
  }

  let baseUrl: string;
  try {
    baseUrl = new URL(gatewayUrl).toString().replace(/\/+$/, '');
  } catch {
    throw new SlotSyncError('gatewayUrl is not a valid URL.', { code: 'invalid_options' });
  }

  const policy = mergePolicy(options.policy);
  const url = new URL(`${baseUrl}/dashboard`);
  url.searchParams.set('tab', 'spaces');
  url.searchParams.set('cid', cid);
  url.searchParams.set('policy', encodePolicy(policy));
  return url.toString();
}
