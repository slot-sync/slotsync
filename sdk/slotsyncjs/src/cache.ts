import { SlotSyncError } from './errors.js';
import type { CacheOptions } from './types.js';
import type { VersionRef } from './version.js';

export interface CachedSlot {
  sid: string;
  version: VersionRef;
  value: Uint8Array;
  size: number;
  updated_at: string;
  /** Monotonic access stamp used only by the local eviction policy. */
  last_used_at?: number;
  /** The checkpoint this value can be patched against (issue #18). */
  checkpointVersion?: VersionRef;
  checkpointValue?: Uint8Array;
}

export interface CacheLimits {
  maxEntries: number;
  maxBytes: number;
}

export interface SlotCacheOptions extends CacheOptions {
  /** Storage scope used by clearScope() to find this app's other tab partitions. */
  scope?: string;
}

export const DEFAULT_CACHE_MAX_ENTRIES = 256;
export const DEFAULT_CACHE_MAX_BYTES = 32 * 1024 * 1024;
const TAB_STORAGE_KEY = 'slotsync.cache-tab-id';
const STORE = 'slots';

let accessClock = 0;
let fallbackTabId: string | null = null;

function nextAccessTime(): number {
  accessClock = Math.max(accessClock + 1, Date.now() * 1000);
  return accessClock;
}

export function resolveCacheLimits(options?: CacheOptions): CacheLimits {
  const maxEntries = options?.maxEntries ?? DEFAULT_CACHE_MAX_ENTRIES;
  const maxBytes = options?.maxBytes ?? DEFAULT_CACHE_MAX_BYTES;
  if (!Number.isSafeInteger(maxEntries) || maxEntries < 0) {
    throw new SlotSyncError('cache.maxEntries must be a non-negative integer.', {
      code: 'invalid_options',
    });
  }
  if (!Number.isSafeInteger(maxBytes) || maxBytes < 0) {
    throw new SlotSyncError('cache.maxBytes must be a non-negative integer.', {
      code: 'invalid_options',
    });
  }
  return { maxEntries, maxBytes };
}

export function cacheEntryBytes(entry: CachedSlot): number {
  return entry.value.byteLength + (entry.checkpointValue?.byteLength ?? 0);
}

/** Oldest entries to remove so the remaining set satisfies both limits. */
export function cacheEvictionVictims(entries: CachedSlot[], limits: CacheLimits): string[] {
  const fallbackTime = (entry: CachedSlot) => {
    const parsed = Date.parse(entry.updated_at);
    return entry.last_used_at ?? (Number.isFinite(parsed) ? parsed * 1000 : 0);
  };
  const ordered = [...entries].sort((a, b) => {
    const at = fallbackTime(a);
    const bt = fallbackTime(b);
    return at - bt || a.sid.localeCompare(b.sid);
  });
  let count = ordered.length;
  let bytes = ordered.reduce((total, entry) => total + cacheEntryBytes(entry), 0);
  const victims: string[] = [];
  for (const entry of ordered) {
    if (count <= limits.maxEntries && bytes <= limits.maxBytes) break;
    victims.push(entry.sid);
    count -= 1;
    bytes -= cacheEntryBytes(entry);
  }
  return victims;
}

function randomId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
}

/**
 * Stable per-tab identifier. New tabs get separate cache partitions. A
 * duplicated tab inherits sessionStorage, so the copies intentionally share a
 * partition and act as co-resident instances with one cache view.
 */
export function getCacheTabId(): string {
  try {
    if (typeof window !== 'undefined' && window.sessionStorage) {
      const existing = window.sessionStorage.getItem(TAB_STORAGE_KEY);
      if (existing) return existing;
      const created = randomId();
      window.sessionStorage.setItem(TAB_STORAGE_KEY, created);
      return created;
    }
  } catch {
    // sessionStorage can be disabled; the in-memory id still isolates instances.
  }
  fallbackTabId ??= randomId();
  return fallbackTabId;
}

function requestResult<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error ?? new Error('IndexedDB request failed'));
  });
}

function transactionDone(transaction: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    transaction.oncomplete = () => resolve();
    transaction.onerror = () => reject(transaction.error ?? new Error('IndexedDB transaction failed'));
    transaction.onabort = () => reject(transaction.error ?? new Error('IndexedDB transaction aborted'));
  });
}

/**
 * Database name is scoped by storage scope and (when supplied) by tab. The
 * no-tab form is the historical scope-wide name, retained for compatibility
 * and for clearing caches created before tab isolation existed.
 */
export function cacheDatabaseName(scope: string, tabId?: string): string {
  return tabId === undefined
    ? `slotsync.${scope}`
    : `slotsync.${scope}.tab.${encodeURIComponent(tabId)}`;
}

function deleteDatabase(name: string): Promise<void> {
  return new Promise((resolve) => {
    if (typeof indexedDB === 'undefined') {
      resolve();
      return;
    }
    try {
      const request = indexedDB.deleteDatabase(name);
      request.onsuccess = () => resolve();
      request.onerror = () => resolve();
      // Another tab closes its connection on versionchange. Waiting on a
      // blocked request could hang logout indefinitely if that tab is frozen.
      request.onblocked = () => resolve();
    } catch {
      resolve();
    }
  });
}

/** Cache contract shared by browser IndexedDB and non-browser stores (#33). */
export interface ValueCache {
  get(sid: string): Promise<CachedSlot | null>;
  put(entry: CachedSlot): Promise<void>;
  delete(sid: string): Promise<void>;
  clear(): Promise<void>;
  all(): Promise<CachedSlot[]>;
  /** Erase every partition belonging to this app scope. */
  clearScope(): Promise<void>;
}

/** Minimal bounded IndexedDB value cache; no runtime dependency. */
export class SlotCache implements ValueCache {
  private readonly dbName: string;
  private readonly scope: string | undefined;
  private readonly limits: CacheLimits;
  private dbPromise: Promise<IDBDatabase> | null = null;

  constructor(dbName: string, options: SlotCacheOptions = {}) {
    this.dbName = dbName;
    this.scope = options.scope;
    this.limits = resolveCacheLimits(options);
  }

  async get(sid: string): Promise<CachedSlot | null> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readwrite');
    const done = transactionDone(transaction);
    const store = transaction.objectStore(STORE);
    const result = await requestResult<CachedSlot | undefined>(store.get(sid));
    if (!result) {
      await done;
      return null;
    }
    const touched = { ...result, last_used_at: nextAccessTime() };
    await requestResult(store.put(touched));
    await done;
    return touched;
  }

  async put(entry: CachedSlot): Promise<void> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readwrite');
    const done = transactionDone(transaction);
    const store = transaction.objectStore(STORE);
    await requestResult(store.put({ ...entry, last_used_at: nextAccessTime() }));
    const entries = await requestResult<CachedSlot[]>(store.getAll());
    for (const sid of cacheEvictionVictims(entries, this.limits)) {
      await requestResult(store.delete(sid));
    }
    await done;
  }

  async delete(sid: string): Promise<void> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readwrite');
    const done = transactionDone(transaction);
    await requestResult(transaction.objectStore(STORE).delete(sid));
    await done;
  }

  async clear(): Promise<void> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readwrite');
    const done = transactionDone(transaction);
    await requestResult(transaction.objectStore(STORE).clear());
    await done;
  }

  async all(): Promise<CachedSlot[]> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readonly');
    return requestResult<CachedSlot[]>(transaction.objectStore(STORE).getAll());
  }

  /** Best-effort erase of every cache partition belonging to this app scope. */
  async clearScope(): Promise<void> {
    const names = new Set<string>([this.dbName]);
    if (this.scope !== undefined) {
      names.add(cacheDatabaseName(this.scope));
      const prefix = `${cacheDatabaseName(this.scope)}.tab.`;
      try {
        if (typeof indexedDB !== 'undefined' && typeof indexedDB.databases === 'function') {
          for (const info of await indexedDB.databases()) {
            if (info.name?.startsWith(prefix)) names.add(info.name);
          }
        }
      } catch {
        // databases() is unavailable in some browsers; erase what we know about.
      }
    }
    await this.close();
    await Promise.all([...names].map(deleteDatabase));
  }

  private async close(): Promise<void> {
    const pending = this.dbPromise;
    this.dbPromise = null;
    if (!pending) return;
    try {
      (await pending).close();
    } catch {
      // The connection never opened.
    }
  }

  private open(): Promise<IDBDatabase> {
    if (this.dbPromise) return this.dbPromise;

    this.dbPromise = new Promise((resolve, reject) => {
      if (typeof indexedDB === 'undefined') {
        reject(new SlotSyncError('IndexedDB is unavailable in this environment.', { code: 'cache_unavailable' }));
        return;
      }

      const request = indexedDB.open(this.dbName, 1);
      request.onupgradeneeded = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains(STORE)) {
          db.createObjectStore(STORE, { keyPath: 'sid' });
        }
      };
      request.onsuccess = () => {
        const db = request.result;
        db.onversionchange = () => {
          db.close();
          this.dbPromise = null;
        };
        resolve(db);
      };
      request.onerror = () => {
        reject(request.error ?? new SlotSyncError('Failed to open IndexedDB.', { code: 'cache_unavailable' }));
      };
    });

    return this.dbPromise;
  }
}
