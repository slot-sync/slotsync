import type { SlotCache, CachedSlot } from './cache.js';
import type { HttpClient } from './http.js';
import type { SlotListResponse, SlotValue } from './types.js';

export type SlotDispatch = (sid: string, value: Uint8Array | null) => void;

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
    const version = await this.http.putSlot(sid, bytes);
    const entry: CachedSlot = {
      sid,
      version,
      value: bytes,
      size: bytes.byteLength,
      updated_at: new Date().toISOString(),
    };
    await this.writeCache(entry);
    this.dispatch(sid, bytes);
  }

  async delete(sid: string): Promise<void> {
    await this.http.deleteSlot(sid);
    await this.deleteCache(sid);
    this.dispatch(sid, null);
  }

  async list(range?: { start: number; end: number }): Promise<SlotListResponse> {
    return this.http.listSlots(range);
  }

  /** Open the change stream (SSE); the sync engine consumes it. */
  openChangeStream(): Promise<Response> {
    return this.http.openChangeStream();
  }

  /** Locally cached version for a slot, or null when it is not cached. */
  async cachedVersion(sid: string): Promise<number | null> {
    const entry = await this.readCache(sid);
    return entry ? entry.version : null;
  }

  /** Fetch one slot, update the cache, and notify subscribers on a version change. */
  refreshSlot(sid: string): Promise<CachedSlot | null> {
    const existing = this.inflight.get(sid);
    if (existing) return existing;

    const pending = this.fetchAndCache(sid).finally(() => {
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

  private async fetchAndCache(sid: string): Promise<CachedSlot | null> {
    const fetched = await this.http.getSlot(sid);

    if (!fetched) {
      const previous = await this.readCache(sid);
      if (previous) {
        await this.deleteCache(sid);
        this.dispatch(sid, null);
      }
      return null;
    }

    const previous = await this.readCache(sid);
    const entry: CachedSlot = {
      sid,
      version: fetched.version,
      value: fetched.value,
      size: fetched.value.byteLength,
      updated_at: new Date().toISOString(),
    };
    await this.writeCache(entry);

    if (!previous || previous.version !== entry.version) {
      this.dispatch(sid, entry.value);
    }
    return entry;
  }

  private async readCache(sid: string): Promise<CachedSlot | null> {
    try {
      return await this.cache.get(sid);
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
