export type Value = string | Uint8Array;

/** @deprecated Prefer {@link Value}; kept for the existing API surface. */
export type SlotValue = Value;

/** Local retention bounds. Eviction is oldest-used first and never time-based. */
export interface CacheOptions {
  /** Maximum retained slots. Defaults to 256; zero disables retention. */
  maxEntries?: number;
  /** Maximum value plus checkpoint bytes. Defaults to 32 MiB; zero disables retention. */
  maxBytes?: number;
}

/** Retry policy for non-conflict failures (429 / network) of conditional writes. */
export interface RetryOptions {
  /** Maximum retries after the first failure. Defaults to 3. */
  maxRetries?: number;
  /** Base delay in milliseconds for exponential backoff. Defaults to 250. */
  baseDelayMs?: number;
  /** Maximum delay in milliseconds for exponential backoff. Defaults to 5000. */
  maxDelayMs?: number;
}

/** A slot as returned by the data-plane list endpoint. */
export interface SlotMeta {
  sid: string;
  version: number;
  incarnation: number;
  size: number;
  updated_at: string;
}

export interface SlotListResponse {
  slots: SlotMeta[];
  total: number;
}

export interface SharedCid {
  id: string;
  ownerId: string;
  ownerEmail: string;
  cid: string;
  granteeId: string;
  granteeEmail: string;
  clientId: string;
  sidPrefix: string;
  canRead: boolean;
  canWrite: boolean;
  canDelete: boolean;
  createdAt: string;
}

export interface ShareInput {
  email: string;
  clientId?: string;
  sidPrefix?: string;
  read?: boolean;
  write?: boolean;
  delete?: boolean;
}

export interface ShareAudit {
  id: string;
  action: 'GRANT' | 'REVOKE' | 'WRITE' | 'DELETE';
  actorId: string;
  ownerId: string;
  cid: string;
  granteeId: string | null;
  clientId: string | null;
  sid: string | null;
  version: number | null;
  incarnation: number | null;
  createdAt: string;
}

export interface IntegrityMetadata {
  algorithm: 'sha-256';
  sha256: string;
  size: number;
  version: number;
  incarnation: number;
  actor_id: string;
}

export interface IntegrityResult {
  sid: string;
  version: number;
  incarnation: number;
  sha256: string;
  expectedSha256?: string;
  verified: boolean;
}

export interface PolicyRetention {
  window: string;
  min_age: number;
  top: number;
  rank: 'age' | 'recency';
  expire_checkpoint: boolean;
  rescan_reclaimed: boolean;
}

/** Policy spec v1 (backend/docs/api-reference/policy-spec-v1.md). */
export interface Policy {
  v: 1;
  retention: PolicyRetention;
}

/**
 * Application-provided policy overrides. The SDK merges each section
 * shallowly into its built-in defaults; arrays (if added later) replace
 * instead of merging.
 */
export interface PolicyConfig {
  retention?: Partial<PolicyRetention>;
}

export interface SlotSyncOptions {
  /** Gateway origin; defaults to window.location.origin. */
  gatewayUrl?: string;
  /**
   * OAuth client_id. When supplied it is used verbatim (pre-registered
   * client). When omitted the SDK registers a public client via RFC 7591
   * `POST /oauth2/register` on first login and reuses the persisted id.
   */
  clientId?: string;
  /** Registered redirect URI. The SDK does not assume a callback path. */
  redirectUri: string;
  /** Client namespace; one SDK instance is bound to one cid. */
  cid: string;
  /** Optional owner id used to disambiguate same-named cids shared by multiple owners. */
  owner?: string;
  /** Policy overrides merged with SDK defaults before authorize. */
  policy?: PolicyConfig;
  /** Reconnect backoff base; subscriptions use conditional single-slot reads. */
  pollInterval?: number;
  /** Bounds for the internal IndexedDB read cache. */
  cache?: CacheOptions;
  /**
   * Token injection mode (e.g. WebUI). When accessToken is supplied, the SDK
   * does not run PKCE, persist tokens, or clear tokens on failure; a 401 is
   * reported to the host application.
   */
  accessToken?: string;
  refreshToken?: string;
  /** Epoch milliseconds. */
  expiresAt?: number;
}
