import type { SlotCache, CachedSlot } from './cache.js';
import { ConvergedError, NetworkError, RateLimitedError, SlotSyncError } from './errors.js';
import type { HttpClient, WriteConditions } from './http.js';
import { compareVersions, versionEquals, versionToken, type VersionRef } from './version.js';
import { decompressPatch } from './zstd.js';
import type { RetryOptions, SlotListResponse, SlotValue, Value } from './types.js';

export type SlotDispatch = (sid: string, value: Uint8Array | null) => void;

interface ResolvedRetryOptions {
  maxRetries: number;
  baseDelayMs: number;
  maxDelayMs: number;
  conflictJitterMs: number;
}

interface SlotSnapshot {
  value: Uint8Array | null;
  version: VersionRef | null;
}

const DEFAULT_MAX_RETRIES = 3;
const DEFAULT_BASE_DELAY_MS = 250;
const DEFAULT_MAX_DELAY_MS = 5000;
const DEFAULT_CONFLICT_JITTER_MS = 50;

function resolveRetryOptions(options?: RetryOptions): ResolvedRetryOptions {
  const maxRetries = options?.maxRetries ?? DEFAULT_MAX_RETRIES;
  const baseDelayMs = options?.baseDelayMs ?? DEFAULT_BASE_DELAY_MS;
  const maxDelayMs = options?.maxDelayMs ?? DEFAULT_MAX_DELAY_MS;
  const conflictJitterMs = options?.conflictJitterMs ?? DEFAULT_CONFLICT_JITTER_MS;
  if (!Number.isFinite(maxRetries) || maxRetries < 0) {
    throw new SlotSyncError('maxRetries must be a non-negative finite number.', {
      code: 'invalid_options',
    });
  }
  if (
    !Number.isFinite(baseDelayMs) ||
    baseDelayMs < 0 ||
    !Number.isFinite(maxDelayMs) ||
    maxDelayMs < 0
  ) {
    throw new SlotSyncError('retry delays must be non-negative finite numbers.', {
      code: 'invalid_options',
    });
  }
  if (!Number.isFinite(conflictJitterMs) || conflictJitterMs < 0) {
    throw new SlotSyncError('conflictJitterMs must be a non-negative finite number.', {
      code: 'invalid_options',
    });
  }
  return { maxRetries: Math.floor(maxRetries), baseDelayMs, maxDelayMs, conflictJitterMs };
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function isPreconditionFailed(error: unknown): boolean {
  return error instanceof SlotSyncError && error.status === 412;
}

function isTransientError(error: unknown): boolean {
  return error instanceof RateLimitedError || error instanceof NetworkError;
}

/** Upgrade cache entries written before versions carried an incarnation. */
function normalizeVersion(value: unknown): VersionRef {
  if (typeof value === 'number') {
    return { incarnation: 0, version: value };
  }
  if (value !== null && typeof value === 'object') {
    const candidate = value as { incarnation?: unknown; version?: unknown };
    if (typeof candidate.version === 'number') {
      return {
        incarnation: typeof candidate.incarnation === 'number' ? candidate.incarnation : 0,
        version: candidate.version,
      };
    }
  }
  return { incarnation: 0, version: 0 };
}

function toBytes(value: SlotValue): Uint8Array {
  return typeof value === 'string' ? new TextEncoder().encode(value) : value;
}

/**
 * Per-instance record of what this SDK instance's subscribers have observed:
 * the highest version delivered for each slot, or `'deleted'` after a
 * deletion notification. Kept in memory on purpose: the IndexedDB cache is
 * shared across tabs/profiles and therefore cannot tell a self-write echo from
 * a change written by another instance.
 */
type DeliveredMark = VersionRef | 'deleted';

export class DataApi {
  private readonly http: HttpClient;
  private readonly cache: SlotCache;
  private readonly dispatch: SlotDispatch;
  private readonly inflight = new Map<string, Promise<CachedSlot | null>>();
  private readonly delivered = new Map<string, DeliveredMark>();

  constructor(http: HttpClient, cache: SlotCache, dispatch: SlotDispatch) {
    this.http = http;
    this.cache = cache;
    this.dispatch = dispatch;
  }

  /** Whether a change-stream version is newer than what this instance has delivered. */
  shouldRefresh(sid: string, version: VersionRef): boolean {
    const known = this.delivered.get(sid);
    if (known === undefined || known === 'deleted') return true;
    return compareVersions(version, known) > 0;
  }

  /** Record a self-write version and deliver the value to this instance's subscribers. */
  private markWritten(sid: string, version: VersionRef): void {
    const known = this.delivered.get(sid);
    if (known !== undefined && known !== 'deleted' && compareVersions(version, known) <= 0) {
      return;
    }
    this.delivered.set(sid, version);
  }

  /**
   * Stale-while-revalidate: a cached value is returned immediately and the
   * network refresh runs in the background (fresh values arrive via subscribe).
   */
  async get(sid: string): Promise<Uint8Array | null> {
    const cached = await this.readCache(sid);
    if (cached) {
      void this.refreshSlot(sid).catch(() => {
        // Offline with a cache entry: keep serving the cached value silently.
      });
      return cached.value;
    }

    const entry = await this.refreshSlot(sid);
    return entry ? entry.value : null;
  }

  async put(sid: string, value: SlotValue): Promise<void> {
    const bytes = toBytes(value);
    const previous = await this.readCache(sid);
    const version = await this.http.putSlot(sid, bytes);
    const entry: CachedSlot = {
      sid,
      version,
      value: bytes,
      size: bytes.byteLength,
      updated_at: new Date().toISOString(),
      // Keep the checkpoint we already hold; the next refresh fixes it if stale.
      checkpointVersion: previous?.checkpointVersion,
      checkpointValue: previous?.checkpointValue,
    };
    await this.writeCache(entry);
    this.markWritten(sid, version);
    this.dispatch(sid, bytes);
  }

  async delete(sid: string): Promise<void> {
    const existed = await this.readCache(sid);
    const known = this.delivered.get(sid);
    await this.http.deleteSlot(sid);
    await this.deleteCache(sid);
    // A repeated delete (already delivered as deleted) does not fire a second callback.
    if (existed || (known !== undefined && known !== 'deleted')) {
      this.delivered.set(sid, 'deleted');
      this.dispatch(sid, null);
    }
  }

  /**
   * Optimistic read-modify-write (issue #68).
   *
   * Reads the current server value (never the stale-while-revalidate cache),
   * calls `merge(old, attempts)`, and writes with `If-Match: <read tag>` (or
   * `If-None-Match: *` when the slot was absent). On `412` the loop re-reads and
   * calls `merge` again with `attempts + 1`; conflict retries are unbounded so
   * the callback decides when to give up (by throwing {@link ConvergedError}).
   * `429` / network failures are retried internally without changing `attempts`.
   */
  async putConditional(
    sid: string,
    merge: (old: Value | null, attempts: number) => Value | Promise<Value>,
    options?: RetryOptions,
  ): Promise<void> {
    const retry = resolveRetryOptions(options);
    let attempts = 0;
    while (true) {
      const snapshot = await this.readFresh(sid, retry);
      let next: Value;
      try {
        next = await merge(snapshot.value, attempts);
      } catch (error) {
        if (error instanceof ConvergedError) return;
        throw error;
      }
      const bytes = toBytes(next);
      const conditions = DataApi.writeConditions(snapshot.version);
      try {
        const version = await this.retryTransient(
          () => this.http.putSlot(sid, bytes, conditions),
          retry,
        );
        await this.writeAfterConditionalPut(sid, version, bytes);
        return;
      } catch (error) {
        if (isPreconditionFailed(error)) {
          attempts += 1;
          // Randomize the retry instant so concurrent losers do not re-collide in lockstep.
          await sleep(Math.random() * retry.conflictJitterMs);
          continue;
        }
        throw error;
      }
    }
  }

  /**
   * Optimistic conditional delete (issue #68).
   *
   * Reads the current server value, calls `predicate(old, attempts)`, and
   * deletes with `If-Match: <read tag>` (or `If-None-Match: *` when absent).
   * A `false` predicate re-reads and re-evaluates with backoff without changing
   * `attempts`; a `412` increments `attempts` and re-runs from the read.
   * `429` / network failures are retried internally without changing `attempts`.
   */
  async deleteConditional(
    sid: string,
    predicate: (old: Value | null, attempts: number) => boolean | Promise<boolean>,
    options?: RetryOptions,
  ): Promise<void> {
    const retry = resolveRetryOptions(options);
    let attempts = 0;
    let falseRounds = 0;
    while (true) {
      const snapshot = await this.readFresh(sid, retry);
      let shouldDelete: boolean;
      try {
        shouldDelete = await predicate(snapshot.value, attempts);
      } catch (error) {
        if (error instanceof ConvergedError) return;
        throw error;
      }
      if (!shouldDelete) {
        const delay = Math.min(retry.baseDelayMs * 2 ** falseRounds, retry.maxDelayMs);
        falseRounds += 1;
        await sleep(delay);
        continue;
      }
      const conditions = DataApi.writeConditions(snapshot.version);
      const cached = await this.readCache(sid);
      try {
        await this.retryTransient(() => this.http.deleteSlot(sid, conditions), retry);
      } catch (error) {
        if (isPreconditionFailed(error)) {
          attempts += 1;
          // Randomize the retry instant so concurrent losers do not re-collide in lockstep.
          await sleep(Math.random() * retry.conflictJitterMs);
          continue;
        }
        throw error;
      }
      await this.deleteCache(sid);
      const known = this.delivered.get(sid);
      if (cached || snapshot.value !== null || (known !== undefined && known !== 'deleted')) {
        this.delivered.set(sid, 'deleted');
        this.dispatch(sid, null);
      }
      return;
    }
  }

  private static writeConditions(version: VersionRef | null): WriteConditions {
    return version ? { ifMatch: versionToken(version) } : { ifNoneMatch: '*' };
  }

  /** Unconditional network read used by the conditional-write loops (404 = null). */
  private async readFresh(sid: string, retry: ResolvedRetryOptions): Promise<SlotSnapshot> {
    const read = await this.retryTransient(() => this.http.getSlot(sid), retry);
    if (!read) return { value: null, version: null };
    if (read.notModified) {
      throw new SlotSyncError('Unexpected 304 for an unconditional slot read.', {
        code: 'invalid_response',
      });
    }
    return { value: read.value, version: read.version };
  }

  private async retryTransient<T>(
    operation: () => Promise<T>,
    options: ResolvedRetryOptions,
  ): Promise<T> {
    let retries = 0;
    while (true) {
      try {
        return await operation();
      } catch (error) {
        if (!isTransientError(error) || retries >= options.maxRetries) throw error;
        const exponential = Math.min(options.baseDelayMs * 2 ** retries, options.maxDelayMs);
        const retryAfter = error instanceof RateLimitedError ? error.retryAfter * 1000 : 0;
        retries += 1;
        await sleep(Math.max(exponential, retryAfter));
      }
    }
  }

  private async writeAfterConditionalPut(
    sid: string,
    version: VersionRef,
    bytes: Uint8Array,
  ): Promise<void> {
    const previous = await this.readCache(sid);
    const entry: CachedSlot = {
      sid,
      version,
      value: bytes,
      size: bytes.byteLength,
      updated_at: new Date().toISOString(),
      checkpointVersion: previous?.checkpointVersion,
      checkpointValue: previous?.checkpointValue,
    };
    await this.writeCache(entry);
    this.markWritten(sid, version);
    this.dispatch(sid, bytes);
  }

  async list(range?: { start: number; end: number }): Promise<SlotListResponse> {
    return this.http.listSlots(range);
  }

  /** Open the change stream (SSE); the sync engine consumes it. */
  openChangeStream(): Promise<Response> {
    return this.http.openChangeStream();
  }

  /**
   * Fetch one slot, update the cache, and notify subscribers when this instance
   * has not yet delivered the current version.
   *
   * @param suppressDeletedCallback used for the first read of a fresh subscription:
   *   a slot that was deleted before the subscription produces no callback.
   */
  refreshSlot(sid: string, suppressDeletedCallback = false): Promise<CachedSlot | null> {
    const existing = this.inflight.get(sid);
    if (existing) return existing;

    const pending = this.fetchAndCache(sid, suppressDeletedCallback).finally(() => {
      this.inflight.delete(sid);
    });
    this.inflight.set(sid, pending);
    return pending;
  }

  async localSlots(): Promise<CachedSlot[]> {
    try {
      return await this.cache.all();
    } catch {
      return [];
    }
  }

  async dropLocal(sid: string): Promise<void> {
    const existing = await this.readCache(sid);
    const known = this.delivered.get(sid);
    if (!existing && (known === undefined || known === 'deleted')) return;
    await this.deleteCache(sid);
    this.delivered.set(sid, 'deleted');
    this.dispatch(sid, null);
  }

  private async fetchAndCache(sid: string, suppressDeletedCallback: boolean): Promise<CachedSlot | null> {
    const previous = await this.readCache(sid);
    const entry = await this.fetchEntry(sid, previous);

    if (!entry) {
      const known = this.delivered.get(sid);
      if (previous || (known !== undefined && known !== 'deleted')) {
        await this.deleteCache(sid);
        if (!suppressDeletedCallback) {
          this.delivered.set(sid, 'deleted');
          this.dispatch(sid, null);
        }
      }
      return null;
    }

    await this.writeCache(entry);
    const known = this.delivered.get(sid);
    // First observation on this instance: the shared cache is only a baseline,
    // never proof that this instance's subscribers already saw the version.
    const changed =
      known === undefined
        ? !previous || !versionEquals(previous.version, entry.version)
        : this.shouldRefresh(sid, entry.version);
    if (changed) {
      this.delivered.set(sid, entry.version);
      this.dispatch(sid, entry.value);
    } else if (known === undefined) {
      this.delivered.set(sid, entry.version);
    }
    return entry;
  }

  /** One network round: delta path when a checkpoint is held, full otherwise (issue #18). */
  private async fetchEntry(sid: string, previous: CachedSlot | null): Promise<CachedSlot | null> {
    if (previous && previous.checkpointVersion !== undefined && previous.checkpointValue) {
      const patch = await this.http.patchSlot(sid, previous.checkpointVersion, previous.version);
      if (patch.notModified) {
        return previous;
      }
      if (patch.encoding === 'zstd-patch' && patch.body) {
        const value = await decompressPatch(patch.body, previous.checkpointValue);
        return {
          sid,
          version: patch.valueVersion ?? previous.version,
          value,
          size: value.byteLength,
          updated_at: new Date().toISOString(),
          checkpointVersion: previous.checkpointVersion,
          checkpointValue: previous.checkpointValue,
        };
      }
      if (patch.body) {
        return this.withCheckpoint(sid, patch.valueVersion ?? previous.version, patch.body);
      }
    }

    const fetched = await this.http.getSlot(
      sid,
      previous ? versionToken(previous.version) : undefined,
    );
    if (!fetched) return null;
    if (fetched.notModified) return previous;
    return this.withCheckpoint(sid, fetched.version, fetched.value);
  }

  /** Full value + the current checkpoint, so the next refresh can use the delta path. */
  private async withCheckpoint(sid: string, version: VersionRef, value: Uint8Array): Promise<CachedSlot> {
    let checkpoint: { version: VersionRef; body: Uint8Array } | null = null;
    try {
      checkpoint = await this.http.checkpointSlot(sid);
    } catch {
      // The checkpoint endpoint is optional; without it the next refresh stays full.
    }
    return {
      sid,
      version,
      value,
      size: value.byteLength,
      updated_at: new Date().toISOString(),
      checkpointVersion: checkpoint?.version,
      checkpointValue: checkpoint?.body,
    };
  }

  private async readCache(sid: string): Promise<CachedSlot | null> {
    try {
      const entry = await this.cache.get(sid);
      if (!entry) return null;
      return {
        ...entry,
        version: normalizeVersion(entry.version),
        checkpointVersion:
          entry.checkpointVersion === undefined
            ? undefined
            : normalizeVersion(entry.checkpointVersion),
      };
    } catch {
      return null;
    }
  }

  private async writeCache(entry: CachedSlot): Promise<void> {
    try {
      await this.cache.put(entry);
    } catch {
      // The SDK remains usable online when IndexedDB is unavailable.
    }
  }

  private async deleteCache(sid: string): Promise<void> {
    try {
      await this.cache.delete(sid);
    } catch {
      // Best-effort cache invalidation.
    }
  }
}
