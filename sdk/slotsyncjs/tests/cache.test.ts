import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  DEFAULT_CACHE_MAX_BYTES,
  DEFAULT_CACHE_MAX_ENTRIES,
  SlotCache,
  cacheDatabaseName,
  cacheEntryBytes,
  cacheEvictionVictims,
  getCacheTabId,
  resolveCacheLimits,
  type CachedSlot,
} from '../src/cache.js';
import { SlotSyncError } from '../src/errors.js';

function entry(
  sid: string,
  value: string,
  updatedAt = '2026-12-07T00:00:00Z',
  checkpoint?: string,
): CachedSlot {
  const bytes = new TextEncoder().encode(value);
  return {
    sid,
    version: { incarnation: 1, version: 1 },
    value: bytes,
    size: bytes.byteLength,
    updated_at: updatedAt,
    checkpointValue: checkpoint === undefined ? undefined : new TextEncoder().encode(checkpoint),
  };
}

describe('cache limits and eviction', () => {
  it('uses bounded defaults and validates both limits', () => {
    expect(resolveCacheLimits()).toEqual({
      maxEntries: DEFAULT_CACHE_MAX_ENTRIES,
      maxBytes: DEFAULT_CACHE_MAX_BYTES,
    });
    expect(resolveCacheLimits({ maxEntries: 0, maxBytes: 0 })).toEqual({ maxEntries: 0, maxBytes: 0 });
    expect(() => resolveCacheLimits({ maxEntries: -1 })).toThrow(SlotSyncError);
    expect(() => resolveCacheLimits({ maxEntries: 1.5 })).toThrow(SlotSyncError);
    expect(() => resolveCacheLimits({ maxBytes: -1 })).toThrow(SlotSyncError);
    expect(() => resolveCacheLimits({ maxBytes: Number.POSITIVE_INFINITY })).toThrow(SlotSyncError);
  });

  it('counts both the value and its checkpoint toward the byte budget', () => {
    expect(cacheEntryBytes(entry('a', 'abc', '2026-12-07T00:00:00Z', 'de'))).toBe(5);

    const entries = [entry('a', 'abc', '2026-12-07T00:00:00Z', 'de'), entry('b', 'xy')];
    expect(cacheEvictionVictims(entries, { maxEntries: 10, maxBytes: 5 })).toEqual(['a']);
  });

  it('evicts least-recently-used entries until both limits are satisfied', () => {
    const entries = [
      { ...entry('a', '1'), last_used_at: 1 },
      { ...entry('b', '22'), last_used_at: 3 },
      { ...entry('c', '333'), last_used_at: 2 },
    ];

    expect(cacheEvictionVictims(entries, { maxEntries: 2, maxBytes: 100 })).toEqual(['a']);
    expect(cacheEvictionVictims(entries, { maxEntries: 10, maxBytes: 2 })).toEqual(['a', 'c']);
    expect(cacheEvictionVictims(entries, { maxEntries: 0, maxBytes: 100 })).toEqual(['a', 'c', 'b']);
    expect(cacheEvictionVictims([], { maxEntries: 0, maxBytes: 0 })).toEqual([]);
  });

  it('falls back to updated_at when an entry has no access stamp', () => {
    const entries = [entry('new', 'x', '2026-12-08T00:00:00Z'), entry('old', 'x', '2026-12-07T00:00:00Z')];

    expect(cacheEvictionVictims(entries, { maxEntries: 1, maxBytes: 100 })).toEqual(['old']);
  });

  it('removes an entry that alone exceeds the byte budget', () => {
    expect(cacheEvictionVictims([entry('huge', '123456')], { maxEntries: 10, maxBytes: 5 })).toEqual([
      'huge',
    ]);
  });
});

describe('cache partitions', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('names the legacy database and each tab partition distinctly', () => {
    expect(cacheDatabaseName('client.cid')).toBe('slotsync.client.cid');
    expect(cacheDatabaseName('client.cid', 'tab one')).toBe('slotsync.client.cid.tab.tab%20one');
    expect(cacheDatabaseName('client.cid', 'tab one')).not.toBe(cacheDatabaseName('client.cid', 'tab two'));
  });

  it('keeps a stable per-tab identifier across calls and reuses it from session storage', () => {
    const map = new Map<string, string>();
    const sessionStorage = {
      getItem: (key: string) => map.get(key) ?? null,
      setItem: (key: string, value: string) => {
        map.set(key, value);
      },
    };
    vi.stubGlobal('window', { sessionStorage });

    const first = getCacheTabId();
    expect(first).toBeTruthy();
    expect(getCacheTabId()).toBe(first);
    expect(map.get('slotsync.cache-tab-id')).toBe(first);
  });

  it('uses an in-memory identifier when session storage is unavailable', () => {
    vi.stubGlobal('window', {
      get sessionStorage() {
        throw new Error('storage disabled');
      },
    });

    const first = getCacheTabId();
    expect(first).toBeTruthy();
    expect(getCacheTabId()).toBe(first);
  });
});

class FakeRequest<T> {
  result: T | undefined;
  error: unknown = null;
  onsuccess: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onupgradeneeded: (() => void) | null = null;
}

class FakeTransaction {
  oncomplete: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  private pending = 0;
  private completed = false;

  constructor(readonly factory: FakeFactory, readonly db: FakeDatabase, readonly storeName: string) {}

  objectStore(name: string): FakeStore {
    if (name !== this.storeName) throw new Error('unknown store');
    return new FakeStore(this);
  }

  request<T>(run: () => T): FakeRequest<T> {
    const request = new FakeRequest<T>();
    this.pending += 1;
    queueMicrotask(() => {
      try {
        request.result = run();
        request.onsuccess?.();
      } catch (error) {
        request.error = error;
        request.onerror?.();
      }
      queueMicrotask(() => {
        this.pending -= 1;
        if (this.pending === 0 && !this.completed) {
          this.completed = true;
          this.oncomplete?.();
        }
      });
    });
    return request;
  }
}

class FakeStore {
  constructor(readonly tx: FakeTransaction) {}

  get(sid: string): FakeRequest<CachedSlot | undefined> {
    return this.tx.request(() => {
      const value = this.tx.factory.records(this.tx.db.name, this.tx.storeName).get(sid);
      return value === undefined ? undefined : structuredClone(value);
    });
  }

  put(value: CachedSlot): FakeRequest<string> {
    return this.tx.request(() => {
      this.tx.factory.records(this.tx.db.name, this.tx.storeName).set(value.sid, structuredClone(value));
      return value.sid;
    });
  }

  delete(sid: string): FakeRequest<undefined> {
    return this.tx.request(() => {
      this.tx.factory.records(this.tx.db.name, this.tx.storeName).delete(sid);
      return undefined;
    });
  }

  clear(): FakeRequest<undefined> {
    return this.tx.request(() => {
      this.tx.factory.records(this.tx.db.name, this.tx.storeName).clear();
      return undefined;
    });
  }

  getAll(): FakeRequest<CachedSlot[]> {
    return this.tx.request(() =>
      [...this.tx.factory.records(this.tx.db.name, this.tx.storeName).values()].map((value) =>
        structuredClone(value),
      ),
    );
  }
}

class FakeDatabase {
  onversionchange: (() => void) | null = null;
  private readonly names = new Set<string>();
  closed = false;

  constructor(readonly factory: FakeFactory, readonly name: string) {}

  get objectStoreNames() {
    return { contains: (name: string) => this.names.has(name) };
  }

  createObjectStore(name: string): void {
    this.names.add(name);
    this.factory.records(this.name, name);
  }

  transaction(name: string, _mode: string): FakeTransaction {
    if (this.closed) throw new Error('database is closed');
    if (!this.names.has(name)) throw new Error('unknown store');
    return new FakeTransaction(this.factory, this, name);
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    this.factory.connections.delete(this);
  }

  forceClose(): void {
    if (this.closed) return;
    this.close();
    queueMicrotask(() => this.onversionchange?.());
  }
}

class FakeFactory {
  readonly connections = new Set<FakeDatabase>();
  readonly openCalls: string[] = [];
  private readonly databases = new Map<string, Map<string, Map<string, CachedSlot>>>();

  records(dbName: string, storeName: string): Map<string, CachedSlot> {
    let stores = this.databases.get(dbName);
    if (!stores) {
      stores = new Map();
      this.databases.set(dbName, stores);
    }
    let records = stores.get(storeName);
    if (!records) {
      records = new Map();
      stores.set(storeName, records);
    }
    return records;
  }

  open(name: string): FakeRequest<FakeDatabase> {
    this.openCalls.push(name);
    const request = new FakeRequest<FakeDatabase>();
    queueMicrotask(() => {
      const existing = [...this.connections].find((db) => db.name === name);
      const isNew = !this.databases.has(name);
      const db = existing ?? new FakeDatabase(this, name);
      if (isNew) this.records(name, 'unused');
      request.result = db;
      if (isNew || !existing) request.onupgradeneeded?.();
      if (![...this.connections].some((connection) => connection.name === name)) {
        this.connections.add(db);
      }
      request.onsuccess?.();
    });
    return request;
  }

  deleteDatabase(name: string): FakeRequest<undefined> {
    const request = new FakeRequest<undefined>();
    queueMicrotask(() => {
      this.databases.delete(name);
      for (const db of [...this.connections]) {
        if (db.name === name) db.forceClose();
      }
      request.result = undefined;
      request.onsuccess?.();
    });
    return request;
  }

  async databases_(): Promise<Array<{ name: string }>> {
    return [...this.databases.keys()].map((name) => ({ name }));
  }
}

function installIndexedDb(): FakeFactory {
  const factory = new FakeFactory();
  const indexedDB = {
    open: (name: string) => factory.open(name),
    deleteDatabase: (name: string) => factory.deleteDatabase(name),
    databases: () => factory.databases_(),
  };
  vi.stubGlobal('indexedDB', indexedDB);
  return factory;
}

describe('SlotCache IndexedDB behavior', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('persists values and stamps access for reads', async () => {
    installIndexedDb();
    const first = new SlotCache('slotsync.test.one');
    await first.put(entry('a', 'hello'));

    const read = await first.get('a');
    expect(read).toMatchObject({ sid: 'a', version: { incarnation: 1, version: 1 } });
    expect(new TextDecoder().decode(read?.value)).toBe('hello');
    expect(read?.last_used_at).toBeTypeOf('number');

    const second = new SlotCache('slotsync.test.one');
    expect(new TextDecoder().decode((await second.get('a'))?.value)).toBe('hello');
  });

  it('evicts least-recently-used entries when the entry limit is exceeded', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.test.lru', { maxEntries: 2, maxBytes: 1024 });
    await cache.put(entry('a', '1'));
    await cache.put(entry('b', '2'));
    await cache.get('a');
    await cache.put(entry('c', '3'));

    expect((await cache.all()).map((value) => value.sid).sort()).toEqual(['a', 'c']);
  });

  it('enforces the byte limit including checkpoint bytes', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.test.bytes', { maxEntries: 10, maxBytes: 3 });
    await cache.put(entry('a', '123'));
    await cache.put(entry('b', '4'));
    expect((await cache.all()).map((value) => value.sid)).toEqual(['b']);

    await cache.put(entry('c', 'x', '2026-12-07T00:00:00Z', 'yyy'));
    expect((await cache.all()).map((value) => value.sid)).toEqual([]);
    expect(await cache.get('c')).toBeNull();
  });

  it('a zero-entry cache does not retain inserted values', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.test.zero', { maxEntries: 0, maxBytes: 1024 });
    await cache.put(entry('a', 'x'));
    expect(await cache.all()).toEqual([]);
  });

  it('clearScope removes only this scope across tab partitions and the legacy database', async () => {
    installIndexedDb();
    const scope = 'client.cid';
    const one = new SlotCache(cacheDatabaseName(scope, 'tab-one'), { scope });
    const two = new SlotCache(cacheDatabaseName(scope, 'tab-two'), { scope });
    const legacy = new SlotCache(cacheDatabaseName(scope), { scope });
    const other = new SlotCache(cacheDatabaseName('another.cid', 'tab-one'), { scope: 'another.cid' });
    await one.put(entry('a', 'one'));
    await two.put(entry('b', 'two'));
    await legacy.put(entry('old', 'legacy'));
    await other.put(entry('x', 'other'));

    await one.clearScope();

    expect(await two.all()).toEqual([]);
    expect(await legacy.all()).toEqual([]);
    expect(await one.all()).toEqual([]);
    expect((await other.all()).map((value) => value.sid)).toEqual(['x']);
  });

  it('opens the scoped database lazily only on the first operation', async () => {
    const factory = installIndexedDb();
    const cache = new SlotCache('slotsync.db');

    expect(factory.openCalls).toEqual([]);
    await expect(cache.get('missing')).resolves.toBeNull();
    expect(factory.openCalls).toEqual(['slotsync.db']);
  });

  it('round-trips values, versions and checkpoint data through IndexedDB', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.db');
    const cached: CachedSlot = {
      ...entry('a', 'hello'),
      version: { incarnation: 1, version: 3 },
      checkpointVersion: { incarnation: 0, version: 1 },
      checkpointValue: new TextEncoder().encode('base'),
    };

    await cache.put(cached);
    const loaded = await cache.get('a');

    expect(loaded).toMatchObject(cached);
    expect(loaded?.value).toBeInstanceOf(Uint8Array);
    expect(new TextDecoder().decode(loaded?.value)).toBe('hello');
    expect(new TextDecoder().decode(loaded?.checkpointValue)).toBe('base');
  });

  it('overwrites an existing sid in place and lists every stored entry', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 'first'));
    await cache.put(entry('b', 'bee'));
    await cache.put({ ...entry('a', 'second'), version: { incarnation: 1, version: 2 } });

    const all = await cache.all();
    expect(all.map((item) => item.sid)).toEqual(['a', 'b']);
    expect(all.find((item) => item.sid === 'a')?.version).toEqual({ incarnation: 1, version: 2 });
    expect(new TextDecoder().decode(all.find((item) => item.sid === 'a')?.value)).toBe('second');
    expect((await cache.get('a'))?.version.version).toBe(2);
  });

  it('deletes a single sid without touching the others and clears the store', async () => {
    installIndexedDb();
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 'a'));
    await cache.put(entry('b', 'b'));

    await cache.delete('a');
    await cache.delete('never-existed');
    expect(await cache.get('a')).toBeNull();
    expect((await cache.all()).map((item) => item.sid)).toEqual(['b']);

    await cache.clear();
    expect(await cache.all()).toEqual([]);
    expect(await cache.get('b')).toBeNull();
  });

  it('reuses one open connection for concurrent and later operations', async () => {
    const factory = installIndexedDb();
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 'a'));
    await cache.put(entry('b', 'b'));
    expect(factory.openCalls).toHaveLength(1);

    await Promise.all([cache.get('a'), cache.get('b'), cache.all()]);
    await cache.get('a');
    expect(factory.openCalls).toHaveLength(1);
  });

  it('closes the connection on versionchange and transparently reopens it', async () => {
    const factory = installIndexedDb();
    const cache = new SlotCache('slotsync.db');
    await cache.put(entry('a', 'kept'));
    const firstConnection = [...factory.connections][0];
    expect(firstConnection).toBeDefined();

    firstConnection?.onversionchange?.();
    expect(firstConnection?.closed).toBe(true);
    expect(new TextDecoder().decode((await cache.get('a'))?.value)).toBe('kept');
    expect(factory.openCalls).toHaveLength(2);
  });

  it('rejects with cache_unavailable when IndexedDB does not exist', async () => {
    vi.stubGlobal('indexedDB', undefined);
    const cache = new SlotCache('slotsync.db');
    await expect(cache.get('a')).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'cache_unavailable',
      message: 'IndexedDB is unavailable in this environment.',
    });
    await expect(cache.put(entry('a', 'a'))).rejects.toMatchObject({ code: 'cache_unavailable' });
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
