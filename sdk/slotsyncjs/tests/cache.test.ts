import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { SlotCache, cacheDatabaseName, type CachedSlot } from '../src/cache.js';

/**
 * A tiny in-memory IndexedDB stand-in. It models only what SlotCache uses:
 * asynchronous requests, transaction completion, one object store, and
 * connection version changes.
 */
type Handler = (() => void) | null;

class FakeRequest<T> {
  result!: T;
  error: unknown = null;
  onsuccess: Handler = null;
  onerror: Handler = null;
  onupgradeneeded: Handler = null;
}

function clone<T>(value: T): T {
  return value === undefined ? value : structuredClone(value);
}

class FakeTransaction {
  oncomplete: Handler = null;
  onerror: Handler = null;
  onabort: Handler = null;
  error: unknown = null;
  private pending = 0;
  private completionQueued = false;
  private readonly records: Map<string, unknown>;

  constructor(records: Map<string, unknown>) {
    this.records = records;
  }

  objectStore(_name: string): FakeObjectStore {
    return new FakeObjectStore(this, this.records);
  }

  request<T>(operation: () => T): FakeRequest<T> {
    const request = new FakeRequest<T>();
    this.pending += 1;
    queueMicrotask(() => {
      try {
        request.result = operation();
      } catch (error) {
        request.error = error;
      }
      if (request.error !== null) request.onerror?.();
      else request.onsuccess?.();
      this.pending -= 1;
      if (this.pending === 0 && !this.completionQueued) {
        this.completionQueued = true;
        queueMicrotask(() => this.oncomplete?.());
      }
    });
    return request;
  }
}

class FakeObjectStore {
  private readonly transaction: FakeTransaction;
  private readonly records: Map<string, unknown>;

  constructor(transaction: FakeTransaction, records: Map<string, unknown>) {
    this.transaction = transaction;
    this.records = records;
  }

  get(sid: string): FakeRequest<unknown> {
    return this.transaction.request(() => clone(this.records.get(sid)));
  }

  put(entry: { sid: string }): FakeRequest<string> {
    return this.transaction.request(() => {
      this.records.set(entry.sid, clone(entry));
      return entry.sid;
    });
  }

  delete(sid: string): FakeRequest<undefined> {
    return this.transaction.request(() => {
      this.records.delete(sid);
      return undefined;
    });
  }

  clear(): FakeRequest<undefined> {
    return this.transaction.request(() => {
      this.records.clear();
      return undefined;
    });
  }

  getAll(): FakeRequest<unknown[]> {
    return this.transaction.request(() => [...this.records.values()].map((entry) => clone(entry)));
  }
}

class FakeDatabase {
  readonly stores = new Map<string, Map<string, unknown>>();
  readonly objectStoreNames = {
    contains: (name: string): boolean => this.stores.has(name),
  };
  closed = false;
  onversionchange: (() => void) | null = null;

  createObjectStore(name: string): void {
    this.stores.set(name, new Map());
  }

  transaction(name: string, _mode: string): FakeTransaction {
    const records = this.stores.get(name);
    if (!records) throw new Error(`missing object store: ${name}`);
    return new FakeTransaction(records);
  }

  close(): void {
    this.closed = true;
  }
}

class FakeIndexedDB {
  readonly databases = new Map<string, FakeDatabase>();
  readonly openCalls: string[] = [];

  open(name: string, _version?: number): FakeRequest<FakeDatabase> {
    this.openCalls.push(name);
    const request = new FakeRequest<FakeDatabase>();
    queueMicrotask(() => {
      const existing = this.databases.get(name);
      const db = existing ?? new FakeDatabase();
      if (!existing) this.databases.set(name, db);
      db.closed = false;
      request.result = db;
      try {
        if (!existing) request.onupgradeneeded?.();
        request.onsuccess?.();
      } catch (error) {
        request.error = error;
        request.onerror?.();
      }
    });
    return request;
  }
}

let fake: FakeIndexedDB;

beforeEach(() => {
  fake = new FakeIndexedDB();
  vi.stubGlobal('indexedDB', fake);
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

function entry(sid: string, version: number, text: string): CachedSlot {
  const value = new TextEncoder().encode(text);
  return {
    sid,
    version: { incarnation: 1, version },
    value,
    size: value.byteLength,
    updated_at: '2026-01-01T00:00:00.000Z',
  };
}

describe('cacheDatabaseName', () => {
  it('scopes the IndexedDB name by storage scope', () => {
    expect(cacheDatabaseName('client.cid')).toBe('slotsync.client.cid');
  });
});

describe('SlotCache', () => {
  it('opens the scoped database and creates the slots store lazily', async () => {
    const cache = new SlotCache('slotsync.db');

    expect(fake.openCalls).toEqual([]);
    await expect(cache.get('missing')).resolves.toBeNull();

    expect(fake.openCalls).toEqual(['slotsync.db']);
    expect(fake.databases.get('slotsync.db')?.stores.has('slots')).toBe(true);
  });

  it('round-trips values, versions, and checkpoint data through IndexedDB', async () => {
    const cache = new SlotCache('slotsync.db');
    const cached: CachedSlot = {
      ...entry('a', 3, 'hello'),
      checkpointVersion: { incarnation: 0, version: 1 },
      checkpointValue: new TextEncoder().encode('base'),
    };

    await cache.put(cached);

    const loaded = await cache.get('a');
    expect(loaded).toEqual(cached);
    expect(loaded?.value).toBeInstanceOf(Uint8Array);
    expect(new TextDecoder().decode(loaded?.value)).toBe('hello');
    expect(new TextDecoder().decode(loaded?.checkpointValue)).toBe('base');
  });

  it('overwrites an existing sid in place and lists every stored entry', async () => {
    const cache = new SlotCache('slotsync.db');

    await cache.put(entry('a', 1, 'first'));
    await cache.put(entry('b', 1, 'bee'));
    await cache.put(entry('a', 2, 'second'));

    const all = await cache.all();
    expect(all.map((item) => item.sid)).toEqual(['a', 'b']);
    expect(all.find((item) => item.sid === 'a')?.version).toEqual({ incarnation: 1, version: 2 });
    expect(new TextDecoder().decode(all.find((item) => item.sid === 'a')?.value)).toBe('second');
    expect((await cache.get('a'))?.version.version).toBe(2);
  });

  it('deletes a single sid without touching the others and clears the store', async () => {
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 1, 'a'));
    await cache.put(entry('b', 1, 'b'));

    await cache.delete('a');
    await cache.delete('never-existed');

    expect(await cache.get('a')).toBeNull();
    expect((await cache.all()).map((item) => item.sid)).toEqual(['b']);

    await cache.clear();

    expect(await cache.all()).toEqual([]);
    expect(await cache.get('b')).toBeNull();
  });

  it('returns null for an empty store', async () => {
    const cache = new SlotCache('slotsync.db');

    await expect(cache.all()).resolves.toEqual([]);
  });

  it('reuses one open connection for concurrent and later operations', async () => {
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 1, 'a'));
    await cache.put(entry('b', 1, 'b'));
    expect(fake.openCalls).toHaveLength(1);

    await Promise.all([cache.get('a'), cache.get('b'), cache.all()]);
    await cache.get('a');

    expect(fake.openCalls).toHaveLength(1);
  });

  it('closes the connection on versionchange and transparently reopens it', async () => {
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 1, 'kept'));
    const firstConnection = fake.databases.get('slotsync.db');
    expect(firstConnection).toBeDefined();

    firstConnection?.onversionchange?.();

    expect(firstConnection?.closed).toBe(true);
    expect(new TextDecoder().decode((await cache.get('a'))?.value)).toBe('kept');
    expect(fake.openCalls).toHaveLength(2);
    expect(fake.databases.get('slotsync.db')?.closed).toBe(false);
  });

  it('rejects with cache_unavailable when IndexedDB does not exist', async () => {
    vi.stubGlobal('indexedDB', undefined);
    const cache = new SlotCache('slotsync.db');

    await expect(cache.get('a')).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'cache_unavailable',
      message: 'IndexedDB is unavailable in this environment.',
    });
    await expect(cache.put(entry('a', 1, 'a'))).rejects.toMatchObject({ code: 'cache_unavailable' });
  });

  it('propagates an IndexedDB open error instead of treating the cache as empty', async () => {
    const open = vi.fn((): FakeRequest<FakeDatabase> => {
      const request = new FakeRequest<FakeDatabase>();
      queueMicrotask(() => {
        request.error = new Error('open blocked');
        request.onerror?.();
      });
      return request;
    });
    vi.stubGlobal('indexedDB', { open });
    const cache = new SlotCache('slotsync.db');

    await expect(cache.get('a')).rejects.toThrow('open blocked');
    await expect(cache.get('a')).rejects.toThrow('open blocked');
    expect(open).toHaveBeenCalledTimes(1);
  });
});
