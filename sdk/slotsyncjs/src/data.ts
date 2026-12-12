import type { SlotCache, CachedSlot } from './cache.js';
import type { HttpClient } from './http.js';
import { versionEquals, versionToken, type VersionRef } from './version.js';
import { decompressPatch } from './zstd.js';
import type { SlotListResponse, SlotValue } from './types.js';

export type SlotDispatch = (sid: string, value: Uint8Array | null) => void;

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
  private readonly cache: SlotCache;
  private readonly dispatch: SlotDispatch;
  private readonly inflight = new Map<string, Promise<CachedSlot | null>>();

  constructor(http: HttpClient, cache: SlotCache, dispatch: SlotDispatch) {
    this.http = http;
    this.cache = cache;
    this.dispatch = dispatch;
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
    this.dispatch(sid, bytes);
  }

  async delete(sid: string): Promise<void> {
    const existed = await this.readCache(sid);
    await this.http.deleteSlot(sid);
    await this.deleteCache(sid);
    // A repeated delete (cache already gone) does not fire a second callback.
    if (existed) this.dispatch(sid, null);
  }

  async list(range?: { start: number; end: number }): Promise<SlotListResponse> {
    return this.http.listSlots(range);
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
   * Fetch one slot, update the cache, and notify subscribers on a version change.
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
    if (!existing) return;
    await this.deleteCache(sid);
    this.dispatch(sid, null);
  }

  private async fetchAndCache(sid: string, suppressDeletedCallback: boolean): Promise<CachedSlot | null> {
    const previous = await this.readCache(sid);
    const entry = await this.fetchEntry(sid, previous);

    if (!entry) {
      if (previous) {
        await this.deleteCache(sid);
        if (!suppressDeletedCallback) this.dispatch(sid, null);
      }
      return null;
    }

    await this.writeCache(entry);
    if (!previous || !versionEquals(previous.version, entry.version)) {
      this.dispatch(sid, entry.value);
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
