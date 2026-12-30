import { AuthManager } from './auth.js';
import type { AuthStatus } from './auth.js';
import { SlotCache, cacheDatabaseName, getCacheTabId, type ValueCache } from './cache.js';
import { BrowserAuthEnvironment, type AuthEnvironment } from './auth-environment.js';
import { DataApi } from './data.js';
import { EventBus } from './events.js';
import type { SlotSyncEventName, SlotSyncListener } from './events.js';
import { SlotSyncError } from './errors.js';
import type { CidDeletedError } from './errors.js';
import { HttpClient } from './http.js';
import { mergePolicy } from './policy-config.js';
import { validatePolicy } from './policy-validate.js';
import { policyEditUrl } from './policy-url.js';
import { clientStorageScope } from './scope.js';
import { assertSid } from './sid.js';
import { Subscriptions, SyncEngine } from './sync.js';
import type {
  IntegrityMetadata,
  IntegrityResult,
  Policy,
  RetryOptions,
  ShareAudit,
  ShareInput,
  SharedCid,
  SlotListResponse,
  SlotSyncOptions,
  SlotValue,
  Value,
} from './types.js';

export * from './errors.js';
export type {
  CacheOptions,
  IntegrityMetadata,
  IntegrityResult,
  Policy,
  PolicyConfig,
  PolicyRetention,
  RetryOptions,
  ShareAudit,
  ShareInput,
  SharedCid,
  SlotListResponse,
  SlotMeta,
  SlotSyncOptions,
  SlotValue,
  Value,
} from './types.js';
export type { AuthStatus } from './auth.js';
export type { AuthEnvironment } from './auth-environment.js';
export type { ValueCache, CachedSlot } from './cache.js';
export type { SlotSyncEventMap, SlotSyncEventName, SlotSyncListener } from './events.js';
export type { VersionRef } from './version.js';
export { compareVersions, parseVersionToken, versionEquals, versionToken } from './version.js';
export { DEFAULT_POLICY } from './policy-config.js';
export { SID_MAX_LENGTH, SID_PATTERN, isSid } from './sid.js';
export { policyEditUrl } from './policy-url.js';
export type { PolicyEditUrlOptions } from './policy-url.js';

export interface SlotSync {
  auth: {
    login(): Promise<void>;
    logout(): Promise<void>;
    readonly status: AuthStatus;
  };
  get(sid: string): Promise<Uint8Array | null>;
  /** Explicit stale-while-revalidate read; unlike get(), may return a cached value. */
  getSWR(sid: string): Promise<Uint8Array | null>;
  put(sid: string, value: SlotValue): Promise<void>;
  delete(sid: string): Promise<void>;
  putConditional(
    sid: string,
    merge: (old: Value | null, attempts: number) => Value | Promise<Value>,
    options?: RetryOptions,
  ): Promise<void>;
  deleteConditional(
    sid: string,
    predicate: (old: Value | null, attempts: number) => boolean | Promise<boolean>,
    options?: RetryOptions,
  ): Promise<void>;
  list(range?: { start: number; end: number }): Promise<SlotListResponse>;
  verify(sid: string, expectedSha256?: string): Promise<IntegrityResult>;
  verifyAll(): Promise<IntegrityResult[]>;
  integrity(sid: string, version?: number): Promise<IntegrityMetadata>;
  subscribe(sid: string, listener: (value: Uint8Array | null) => void): () => void;
  policy: {
    get(): Promise<Policy>;
    /** WebUI policy-editor URL prefilled with this instance's merged policy. */
    editUrl(): string;
  };
  sharing: {
    list(): Promise<SharedCid[]>;
    grant(input: ShareInput): Promise<SharedCid>;
    revoke(shareId: string): Promise<void>;
    audit(): Promise<ShareAudit[]>;
    sharedWithMe(): Promise<SharedCid[]>;
  };
  on<K extends SlotSyncEventName>(event: K, listener: SlotSyncListener<K>): () => void;
  /** Stop subscriptions and release the change stream (process exit on Node). */
  close(): void;
}

const DEFAULT_POLL_INTERVAL_MS = 30_000;

function resolveBaseUrl(gatewayUrl: string | undefined, origin: string): string {
  if (!gatewayUrl) return origin.replace(/\/+$/, '');

  try {
    return new URL(gatewayUrl, origin).toString().replace(/\/+$/, '');
  } catch {
    throw new SlotSyncError('gatewayUrl is not a valid URL.', { code: 'invalid_options' });
  }
}

function requireNonEmpty(value: string, name: string): void {
  if (typeof value !== 'string' || value.length === 0) {
    throw new SlotSyncError(`${name} is required.`, { code: 'invalid_options' });
  }
}

/**
 * Create one SlotSync client. The instance is bound to a single OAuth client
 * and a single cid; use separate instances for separate namespaces.
 */
/** Runtime-specific services for the shared client factory (#33). */
export interface SlotSyncRuntime {
  /** Origin used to resolve a relative gatewayUrl. */
  origin(): string;
  environment: AuthEnvironment;
  createCache(storageScope: string): ValueCache;
  userAgent?: string;
}

export function createSlotSync(options: SlotSyncOptions): SlotSync {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    throw new SlotSyncError(
      'The browser entry needs window, document and IndexedDB; use @slot-sync/slotsyncjs/node on non-browser runtimes.',
      { code: 'unsupported_environment' },
    );
  }
  return createSlotSyncWithRuntime(options, {
    origin: () => window.location.origin,
    environment: new BrowserAuthEnvironment(),
    createCache: (storageScope) =>
      new SlotCache(cacheDatabaseName(storageScope, getCacheTabId()), {
        ...options.cache,
        scope: storageScope,
      }),
  });
}

/** Shared factory; hosts supply cache and auth environment capabilities. */
export function createSlotSyncWithRuntime(
  options: SlotSyncOptions,
  runtime: SlotSyncRuntime,
): SlotSync {

  if (options.clientId !== undefined) requireNonEmpty(options.clientId, 'clientId');
  requireNonEmpty(options.redirectUri, 'redirectUri');
  requireNonEmpty(options.cid, 'cid');
  if (options.owner !== undefined) requireNonEmpty(options.owner, 'owner');

  if (options.accessToken !== undefined && options.accessToken.length === 0) {
    throw new SlotSyncError('accessToken must not be empty when injecting tokens.', {
      code: 'invalid_options',
    });
  }

  if (
    !options.accessToken &&
    (options.refreshToken !== undefined || options.expiresAt !== undefined)
  ) {
    throw new SlotSyncError('accessToken is required when injecting tokens.', {
      code: 'invalid_options',
    });
  }

  const pollInterval = options.pollInterval ?? DEFAULT_POLL_INTERVAL_MS;
  if (!Number.isFinite(pollInterval) || pollInterval < 1000) {
    throw new SlotSyncError('pollInterval must be at least 1000 ms.', {
      code: 'invalid_options',
    });
  }

  const events = new EventBus();
  const policy = mergePolicy(options.policy);
  const baseUrl = resolveBaseUrl(options.gatewayUrl, runtime.origin());
  const storageScope = clientStorageScope({
    baseUrl,
    clientId: options.clientId,
    cid: options.cid,
    owner: options.owner,
    redirectUri: options.redirectUri,
  });
  const cache = runtime.createCache(storageScope);

  const injected =
    options.accessToken !== undefined
      ? {
          accessToken: options.accessToken,
          refreshToken: options.refreshToken,
          expiresAt: options.expiresAt,
        }
      : undefined;

  // Injected-token instances never send a `policy` parameter, so there is
  // nothing to check for them. Otherwise the merged policy is validated once,
  // here, so a bad value throws before any browser redirect (#22).
  if (injected === undefined) validatePolicy(policy);

  const auth = new AuthManager({
    baseUrl,
    clientId: options.clientId,
    redirectUri: options.redirectUri,
    cid: options.cid,
    policy,
    cache,
    events,
    injected,
    environment: runtime.environment,
  });

  let cidDeletedReported = false;
  const handleCidDeleted = async (error: CidDeletedError) => {
    await cache.clearScope().catch(() => undefined);
    if (cidDeletedReported) return;
    cidDeletedReported = true;
    events.emit('cid-deleted', error);
  };

  const http = new HttpClient({
    baseUrl,
    cid: options.cid,
    owner: options.owner,
    getAccessToken: () => auth.getAccessToken(),
    refreshAccessToken: () => auth.refreshAccessToken(),
    isInjected: injected !== undefined,
    onScopeDenied: (error) => events.emit('scope-denied', error),
    onCidDeleted: handleCidDeleted,
    onInjectedAuthRejected: (error) => events.emit('auth-expired', error),
    userAgent: runtime.userAgent,
  });

  const subscriptions = new Subscriptions();
  const data = new DataApi(http, cache, (sid, value) => subscriptions.dispatch(sid, value));
  const sync = new SyncEngine({
    data,
    subscriptions,
    events,
    pollInterval,
    onCidDeleted: handleCidDeleted,
  });

  return {
    auth: {
      login: () => auth.login(),
      logout: () => auth.logout(),
      get status() {
        return auth.status;
      },
    },
    get: (sid) => data.get(sid),
    getSWR: (sid) => data.getSWR(sid),
    put: (sid, value) => data.put(sid, value),
    delete: (sid) => data.delete(sid),
    putConditional: (sid, merge, options) => data.putConditional(sid, merge, options),
    deleteConditional: (sid, predicate, options) => data.deleteConditional(sid, predicate, options),
    list: (range) => data.list(range),
    verify: (sid, expectedSha256) => data.verify(sid, expectedSha256),
    verifyAll: () => data.verifyAll(),
    integrity: (sid, version) => data.integrity(sid, version),
    subscribe: (sid, listener) => {
      assertSid(sid);
      return sync.subscribe(sid, listener);
    },
    policy: {
      get: () => http.getPolicy(),
      editUrl: () => policyEditUrl({ gatewayUrl: baseUrl, cid: options.cid, policy }),
    },
    sharing: {
      list: () => http.listShares(),
      grant: (input) => http.grantShare(input),
      revoke: (shareId) => http.revokeShare(shareId),
      audit: () => http.shareAudit(),
      sharedWithMe: () => http.sharedWithMe(),
    },
    on: (event, listener) => events.on(event, listener),
    close: () => sync.close(),
  };
}
