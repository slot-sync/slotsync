import type { ValueCache, CachedSlot } from './cache.js';
import { ConvergedError, NetworkError, RateLimitedError, SlotSyncError } from './errors.js';
import type { HttpClient, WriteConditions } from './http.js';
import { compareVersions, versionToken, type VersionRef } from './version.js';
import { verifySlotRead } from './integrity.js';
import { decompressPatch } from './zstd.js';
import { assertSid } from './sid.js';
import type {
  IntegrityMetadata,
  IntegrityResult,
  RetryOptions,
  SlotListResponse,
  SlotValue,
  Value,
} from './types.js';

export type SlotDispatch = (sid: string, value: Uint8Array | null) => void;

/** What this instance last told its subscribers about a slot. */
type DeliveredState = VersionRef | 'deleted';

interface ResolvedRetryOptions {
  maxRetries: number;
  baseDelayMs: number;
  maxDelayMs: number;
}

interface SlotSnapshot {
  value: Uint8Array | null;
  version: VersionRef | null;
}

const DEFAULT_MAX_RETRIES = 3;
const DEFAULT_BASE_DELAY_MS = 250;
const DEFAULT_MAX_DELAY_MS = 5000;

function resolveRetryOptions(options?: RetryOptions): ResolvedRetryOptions {
  const maxRetries = options?.maxRetries ?? DEFAULT_MAX_RETRIES;
  const baseDelayMs = options?.baseDelayMs ?? DEFAULT_BASE_DELAY_MS;
  const maxDelayMs = options?.maxDelayMs ?? DEFAULT_MAX_DELAY_MS;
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
  return { maxRetries: Math.floor(maxRetries), baseDelayMs, maxDelayMs };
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

export class DataApi {
  private readonly http: HttpClient;
  private readonly cache: ValueCache;
  private readonly dispatch: SlotDispatch;
  private readonly inflight = new Map<
    string,
    { epoch: number; promise: Promise<CachedSlot | null> }
  >();
  /**
   * Per-instance delivery ledger. The cache is only an optimization: whether
   * this client returns a value, calls a subscriber, or reports an error must
   * not depend on whether a value happened to be present in IndexedDB.
   */
  private readonly delivered = new Map<string, DeliveredState>();
  /** Bumped by every local state change so stale in-flight reads cannot overwrite it. */
  private readonly epochs = new Map<string, number>();
  /** Serializes cache writes/deletes in state-change order. */
  private cacheQueue: Promise<void> = Promise.resolve();

  constructor(http: HttpClient, cache: ValueCache, dispatch: SlotDispatch) {
    this.http = http;
    this.cache = cache;
    this.dispatch = dispatch;
  }

  /**
   * Pass-through read: return the server's current value (or null for a deleted
   * slot). Only a network failure falls back to the last cached value, if any.
   */
  async get(sid: string): Promise<Uint8Array | null> {
    assertSid(sid);
    try {
      const entry = await this.refreshSlot(sid);
      return entry ? entry.value : null;
    } catch (error) {
      if (!(error instanceof NetworkError)) throw error;
      const cached = await this.readCache(sid);
      if (cached) return cached.value;
      throw error;
    }
  }

  /**
   * Explicit stale-while-revalidate read: a cached value is returned
   * immediately and a network refresh runs in the background (fresh values
   * arrive through subscribers). Without a cached value this waits for the
   * network, like {@link get}.
   */
  async getSWR(sid: string): Promise<Uint8Array | null> {
    assertSid(sid);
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
    assertSid(sid);
    const bytes = toBytes(value);
    const previous = await this.readCache(sid);
    const version = await this.http.putSlot(sid, bytes);
    if (!this.recordWrite(sid, version)) return;
    this.dispatch(sid, bytes);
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
  }

  async delete(sid: string): Promise<void> {
    assertSid(sid);
    await this.http.deleteSlot(sid);
    const wasLive = this.isLive(sid);
    this.markDeleted(sid);
    if (wasLive) this.dispatch(sid, null);
    await this.deleteCache(sid);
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
    assertSid(sid);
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
    assertSid(sid);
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
      try {
        await this.retryTransient(() => this.http.deleteSlot(sid, conditions), retry);
      } catch (error) {
        if (isPreconditionFailed(error)) {
          attempts += 1;
          continue;
        }
        throw error;
      }
      const wasLive = this.isLive(sid);
      this.markDeleted(sid);
      // A fresh conditional read that observed bytes is a new lifecycle even
      // when this instance's ledger already held a tombstone from before.
      if (wasLive || snapshot.value !== null) this.dispatch(sid, null);
      await this.deleteCache(sid);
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
    if (!this.recordWrite(sid, version)) return;
    this.dispatch(sid, bytes);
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
  }

  async list(range?: { start: number; end: number }): Promise<SlotListResponse> {
    return this.http.listSlots(range);
  }

  async verify(sid: string, expectedSha256?: string): Promise<IntegrityResult> {
    return verifySlotRead(sid, await this.http.getSlot(sid), expectedSha256);
  }

  async verifyAll(): Promise<IntegrityResult[]> {
    const first = await this.http.listSlots({ start: 0, end: 100 });
    const results: IntegrityResult[] = [];
    for (let start = 0; start < first.total; start += 100) {
      const page = start === 0 ? first : await this.http.listSlots({ start, end: start + 100 });
      for (const slot of page.slots) results.push(await this.verify(slot.sid));
    }
    return results;
  }

  async integrity(sid: string, version?: number): Promise<IntegrityMetadata> {
    return this.http.getIntegrity(sid, version);
  }

  /** Open the change stream (SSE); the sync engine consumes it. */
  openChangeStream(): Promise<Response> {
    return this.http.openChangeStream();
  }

  /** Locally cached version for a slot, or null when it is not cached. */
  async cachedVersion(sid: string): Promise<VersionRef | null> {
    const entry = await this.readCache(sid);
    return entry ? entry.version : null;
  }

  /**
   * Whether a frame/version is newer than what this instance has delivered.
   * Unlike {@link cachedVersion} this does not depend on the cache retaining it.
   */
  shouldRefresh(sid: string, version: VersionRef): boolean {
    const known = this.delivered.get(sid);
    return (
      known === undefined ||
      known === 'deleted' ||
      compareVersions(version, known) > 0
    );
  }

  /**
   * Fetch one slot, update the cache, and notify subscribers on a version change.
   *
   * @param suppressDeletedCallback used for the first read of a fresh subscription:
   *   a slot that was deleted before the subscription produces no callback.
   */
  refreshSlot(sid: string, suppressDeletedCallback = false): Promise<CachedSlot | null> {
    const existing = this.inflight.get(sid);
    if (existing && existing.epoch === this.epochOf(sid)) return existing.promise;

    const epoch = this.epochOf(sid);
    const pending = this.fetchAndCache(sid, suppressDeletedCallback).finally(() => {
      if (this.inflight.get(sid)?.promise === pending) this.inflight.delete(sid);
    });
    this.inflight.set(sid, { epoch, promise: pending });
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
    // A stream deletion is an observable transition even if this instance
    // never managed to deliver the previous value. Only a tombstone already
    // recorded in the ledger suppresses a duplicate callback.
    const alreadyDeleted = this.delivered.get(sid) === 'deleted';
    this.markDeleted(sid);
    if (!alreadyDeleted) this.dispatch(sid, null);
    await this.deleteCache(sid);
  }

  private async fetchAndCache(sid: string, suppressDeletedCallback: boolean): Promise<CachedSlot | null> {
    const epoch = this.epochOf(sid);
    const previous = await this.readCache(sid);
    const entry = await this.fetchEntry(sid, previous);

    // A local write/delete/event landed while this read was in flight. Its
    // result may already be stale, so it must not overwrite or notify.
    if (this.epochOf(sid) !== epoch) return entry;

    if (!entry) {
      const known = this.delivered.get(sid);
      if (known === 'deleted') {
        // Another co-resident instance may have written an old in-flight read
        // back into the shared cache. A server confirmation of absence must
        // still win over that cache entry.
        await this.deleteCache(sid);
        return null;
      }
      this.markDeleted(sid);
      const stateEpoch = this.epochOf(sid);
      await this.deleteCache(sid);
      if (
        known !== undefined &&
        !suppressDeletedCallback &&
        this.epochOf(sid) === stateEpoch
      ) {
        this.dispatch(sid, null);
      }
      return null;
    }

    const known = this.delivered.get(sid);
    if (
      known !== undefined &&
      known !== 'deleted' &&
      compareVersions(entry.version, known) <= 0
    ) {
      // A cached baseline never suppresses a delivery: only the ledger does.
      if (compareVersions(entry.version, known) === 0) await this.writeCache(entry);
      return entry;
    }

    this.delivered.set(sid, entry.version);
    this.bumpEpoch(sid);
    const stateEpoch = this.epochOf(sid);
    await this.writeCache(entry);
    if (this.epochOf(sid) === stateEpoch) {
      this.dispatch(sid, entry.value);
    }
    return entry;
  }

  /** One network round: delta path when a checkpoint is held, full otherwise (issue #18). */
  private async fetchEntry(sid: string, previous: CachedSlot | null): Promise<CachedSlot | null> {
    if (previous && previous.checkpointVersion !== undefined && previous.checkpointValue) {
      let patch;
      try {
        patch = await this.http.patchSlot(sid, previous.checkpointVersion, previous.version);
      } catch (error) {
        // The patch endpoint reports a missing slot as a 404 error (unlike a
        // full GET). It means the cached value is gone, not that the read
        // failed, so expose the same null a cache-less pass-through read gets.
        if (
          error instanceof SlotSyncError &&
          error.status === 404 &&
          error.code === 'slot_not_found'
        ) {
          return null;
        }
        throw error;
      }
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
    await this.enqueueCache(async () => {
      try {
        const existing = await this.cache.get(entry.sid);
        if (existing && compareVersions(normalizeVersion(existing.version), entry.version) > 0) {
          return;
        }
        await this.cache.put(entry);
      } catch {
        // The SDK remains usable online when IndexedDB is unavailable.
      }
    });
  }

  private async deleteCache(sid: string): Promise<void> {
    await this.enqueueCache(async () => {
      try {
        await this.cache.delete(sid);
      } catch {
        // Best-effort cache invalidation.
      }
    });
  }

  private enqueueCache(operation: () => Promise<void>): Promise<void> {
    const next = this.cacheQueue.then(operation, operation);
    this.cacheQueue = next.catch(() => undefined);
    return this.cacheQueue;
  }

  private epochOf(sid: string): number {
    return this.epochs.get(sid) ?? 0;
  }

  private bumpEpoch(sid: string): void {
    this.epochs.set(sid, this.epochOf(sid) + 1);
  }

  private isLive(sid: string): boolean {
    const known = this.delivered.get(sid);
    return known !== undefined && known !== 'deleted';
  }

  /** Record a successful write unless an older response arrived out of order. */
  private recordWrite(sid: string, version: VersionRef): boolean {
    const known = this.delivered.get(sid);
    if (
      known !== undefined &&
      known !== 'deleted' &&
      compareVersions(version, known) <= 0
    ) {
      return false;
    }
    this.delivered.set(sid, version);
    this.bumpEpoch(sid);
    return true;
  }

  /** Mark a slot deleted locally; only a previously live version is a callback transition. */
  private markDeleted(sid: string): void {
    if (this.delivered.get(sid) === 'deleted') return;
    this.delivered.set(sid, 'deleted');
    this.bumpEpoch(sid);
  }
}
