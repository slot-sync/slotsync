import { SlotSyncError } from './errors.js';
import type { VersionRef } from './version.js';

export interface CachedSlot {
  sid: string;
  version: VersionRef;
  value: Uint8Array;
  size: number;
  updated_at: string;
  /** The checkpoint this value can be patched against (issue #18). */
  checkpointVersion?: VersionRef;
  checkpointValue?: Uint8Array;
}

const STORE = 'slots';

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

/** Database name is scoped by clientId + cid so instances never share values. */
export function cacheDatabaseName(clientId: string, cid: string): string {
  return `slotsync.${encodeURIComponent(clientId)}.${encodeURIComponent(cid)}`;
}

/** Minimal IndexedDB value cache; no runtime dependency. */
export class SlotCache {
  private readonly dbName: string;
  private dbPromise: Promise<IDBDatabase> | null = null;

  constructor(dbName: string) {
    this.dbName = dbName;
  }

  async get(sid: string): Promise<CachedSlot | null> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readonly');
    const result = await requestResult<CachedSlot | undefined>(
      transaction.objectStore(STORE).get(sid),
    );
    return result ?? null;
  }

  async put(entry: CachedSlot): Promise<void> {
    const db = await this.open();
    const transaction = db.transaction(STORE, 'readwrite');
    const done = transactionDone(transaction);
    await requestResult(transaction.objectStore(STORE).put(entry));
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
