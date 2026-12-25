import { describe, expect, it, vi } from 'vitest';
import type { CachedSlot, SlotCache } from '../src/cache.js';
import { DataApi } from '../src/data.js';
import { NetworkError, SlotSyncError } from '../src/errors.js';
import type { HttpClient, SlotRead } from '../src/http.js';
import type { VersionRef } from '../src/version.js';

class MemoryCache {
  readonly map = new Map<string, CachedSlot>();

  async get(sid: string): Promise<CachedSlot | null> {
    return this.map.get(sid) ?? null;
  }

  async put(entry: CachedSlot): Promise<void> {
    this.map.set(entry.sid, entry);
  }

  async delete(sid: string): Promise<void> {
    this.map.delete(sid);
  }

  async clear(): Promise<void> {
    this.map.clear();
  }

  async all(): Promise<CachedSlot[]> {
    return [...this.map.values()];
  }
}

function encode(value: string): Uint8Array {
  return new TextEncoder().encode(value);
}

function decode(value: Uint8Array | null): string | null {
  return value ? new TextDecoder().decode(value) : null;
}

const V1: VersionRef = { incarnation: 1, version: 1 };
const V2: VersionRef = { incarnation: 1, version: 2 };

function cached(sid: string, value: string, version: VersionRef = V1): CachedSlot {
  return {
    sid,
    version,
    value: encode(value),
    size: encode(value).byteLength,
    updated_at: '2026-12-07T00:00:00Z',
  };
}

function read(value: string, version: VersionRef = V1): SlotRead {
  return { notModified: false, value: encode(value), version };
}

function fakeHttp() {
  return {
    getSlot: vi.fn(),
    patchSlot: vi.fn(),
    checkpointSlot: vi.fn(),
    putSlot: vi.fn(),
    deleteSlot: vi.fn(),
    listSlots: vi.fn(),
  } as unknown as HttpClient;
}

function makeData(http: HttpClient, cache = new MemoryCache()) {
  const dispatched: Array<[string, string | null]> = [];
  const data = new DataApi(http, cache as unknown as SlotCache, (sid, value) => {
    dispatched.push([sid, decode(value)]);
  });
  return { cache, data, dispatched };
}

describe('DataApi pass-through reads and SWR', () => {
  it('get returns the server value instead of a stale cache value and replaces it', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'old', V1));
    vi.mocked(http.getSlot).mockResolvedValue(read('new', V2));

    expect(decode(await data.get('a'))).toBe('new');
    expect(dispatched).toEqual([['a', 'new']]);
    expect(cache.map.get('a')).toMatchObject({ value: encode('new'), version: V2 });
    expect(vi.mocked(http.getSlot).mock.calls[0]).toEqual(['a', '1:1']);
  });

  it('get still delivers the first successful read when a 304 supplies cached bytes', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'same', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockResolvedValue({ notModified: true });

    expect(decode(await data.get('a'))).toBe('same');
    expect(dispatched).toEqual([['a', 'same']]);
    expect(vi.mocked(http.getSlot)).toHaveBeenCalledWith('a', '1:1');
  });

  it('get does not dispatch again for a version this instance already delivered', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'same', V1));
    vi.mocked(http.getSlot).mockResolvedValue({ notModified: true });

    await data.get('a');
    expect(dispatched).toEqual([['a', 'same']]);
    dispatched.length = 0;

    await data.get('a');
    expect(dispatched).toEqual([]);
    expect(cache.map.has('a')).toBe(true);
  });

  it('get falls back to the cache on a network failure without dispatching it as fresh', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'old', V1));
    const { data, dispatched } = makeData(http, cache);
    const error = new NetworkError('offline');
    vi.mocked(http.getSlot).mockRejectedValue(error);

    expect(decode(await data.get('a'))).toBe('old');
    expect(dispatched).toEqual([]);
    expect(cache.map.get('a')).toMatchObject({ value: encode('old'), version: V1 });
  });

  it('get rethrows NetworkError when there is no cached value', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    const error = new NetworkError('offline');
    vi.mocked(http.getSlot).mockRejectedValue(error);

    await expect(data.get('a')).rejects.toBe(error);
  });

  it('get treats a slot deleted behind a cached checkpoint as null, not as a cache hit', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', {
      ...cached('a', 'old', V1),
      checkpointVersion: V1,
      checkpointValue: encode('old'),
    });
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.patchSlot).mockRejectedValue(
      new SlotSyncError('slot not found', { code: 'slot_not_found', status: 404 }),
    );

    expect(await data.get('a')).toBeNull();
    expect(cache.map.has('a')).toBe(false);
    expect(dispatched).toEqual([]);
    expect(vi.mocked(http.getSlot)).not.toHaveBeenCalled();
  });

  it('get does not hide a non-network error behind a cached value', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'old', V1));
    const { data, dispatched } = makeData(http, cache);
    const error = new SlotSyncError('expired', { code: 'auth_expired', status: 401 });
    vi.mocked(http.getSlot).mockRejectedValue(error);

    await expect(data.get('a')).rejects.toBe(error);
    expect(dispatched).toEqual([]);
    expect(cache.map.has('a')).toBe(true);
  });

  it('getSWR returns cached bytes immediately and dispatches the background refresh', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'old', V1));
    const { data, dispatched } = makeData(http, cache);
    let finish!: (value: SlotRead) => void;
    vi.mocked(http.getSlot).mockReturnValue(
      new Promise<SlotRead>((resolve) => {
        finish = resolve;
      }),
    );

    expect(decode(await data.getSWR('a'))).toBe('old');
    expect(dispatched).toEqual([]);
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(1));

    finish(read('new', V2));
    await vi.waitFor(() => expect(dispatched).toEqual([['a', 'new']]));
    expect(cache.map.get('a')).toMatchObject({ value: encode('new'), version: V2 });
  });

  it('getSWR keeps serving a cached value silently while offline', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'old', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockRejectedValue(new NetworkError('offline'));

    expect(decode(await data.getSWR('a'))).toBe('old');
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(1));
    await Promise.resolve();
    expect(dispatched).toEqual([]);
    expect(cache.map.has('a')).toBe(true);
  });

  it('getSWR fetches normally without a cached value', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('network', V1));

    expect(decode(await data.getSWR('a'))).toBe('network');
    expect(dispatched).toEqual([['a', 'network']]);
  });
});

describe('DataApi callback ledger', () => {
  it('a cached value alone does not suppress the first real delivery', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'same', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockResolvedValue(read('same', V1));

    await data.get('a');

    expect(dispatched).toEqual([['a', 'same']]);
  });

  it('a cache entry is not proof that this instance delivered a value before a deletion', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'stale', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockResolvedValue(null);

    await data.refreshSlot('a');

    expect(dispatched).toEqual([]);
    expect(cache.map.has('a')).toBe(false);
  });

  it('suppresses the deletion callback for the first read of a fresh subscription', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'stale', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockResolvedValue(null);

    await data.refreshSlot('a', true);

    expect(dispatched).toEqual([]);
    expect(cache.map.has('a')).toBe(false);
  });

  it('notifies a delivered value being deleted once, even after the cache entry is gone', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('live', V1));
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);
    await data.get('d');
    cache.map.delete('d');
    dispatched.length = 0;

    await data.delete('d');
    await data.delete('d');

    expect(dispatched).toEqual([['d', null]]);
    expect(cache.map.has('d')).toBe(false);
  });

  it('a prefilled cache entry does not cause a first delete to notify subscribers', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('d', cached('d', 'gone', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    await data.delete('d');

    expect(dispatched).toEqual([]);
    expect(cache.map.has('d')).toBe(false);
  });

  it('dropLocal reports a stream deletion without needing a cached value', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);

    await data.dropLocal('d');
    await data.dropLocal('d');

    expect(dispatched).toEqual([['d', null]]);
  });

  it('a confirmed 404 clears a stale cache entry even after the instance already saw a deletion', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    const { data, dispatched } = makeData(http, cache);
    await data.dropLocal('d');
    dispatched.length = 0;
    cache.map.set('d', cached('d', 'resurrected-stale', V1));
    vi.mocked(http.getSlot).mockResolvedValue(null);

    expect(await data.get('d')).toBeNull();
    expect(cache.map.has('d')).toBe(false);
    expect(dispatched).toEqual([]);
  });

  it('conditional delete of a recreated value notifies despite an earlier tombstone', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    await data.dropLocal('d');
    dispatched.length = 0;
    vi.mocked(http.getSlot).mockResolvedValue(read('recreated', V1));
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    await data.deleteConditional('d', () => true);

    expect(dispatched).toEqual([['d', null]]);
    expect(vi.mocked(http.deleteSlot)).toHaveBeenCalledWith('d', { ifMatch: '1:1' });
  });

  it('a stale in-flight read cannot overwrite a local put or duplicate its callback', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    let finish!: (value: SlotRead) => void;
    vi.mocked(http.getSlot).mockReturnValue(
      new Promise<SlotRead>((resolve) => {
        finish = resolve;
      }),
    );
    vi.mocked(http.putSlot).mockResolvedValue(V2);

    const pendingGet = data.get('a');
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(1));
    await data.put('a', 'local');
    finish(read('remote-old', V1));
    await pendingGet;

    expect(dispatched).toEqual([['a', 'local']]);
    expect(cache.map.get('a')).toMatchObject({ value: encode('local'), version: V2 });
  });

  it('a read issued after a local put does not join the older in-flight read', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    let finish!: (value: SlotRead) => void;
    vi.mocked(http.getSlot).mockReturnValueOnce(
      new Promise<SlotRead>((resolve) => {
        finish = resolve;
      }),
    );
    vi.mocked(http.putSlot).mockResolvedValue(V2);

    const pendingGet = data.get('a');
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(1));
    await data.put('a', 'local');
    vi.mocked(http.getSlot).mockResolvedValue(read('local', V2));

    expect(decode(await data.get('a'))).toBe('local');
    expect(vi.mocked(http.getSlot)).toHaveBeenCalledTimes(2);

    finish(read('remote-old', V1));
    expect(decode(await pendingGet)).toBe('remote-old');
    expect(dispatched).toEqual([['a', 'local']]);
    expect(cache.map.get('a')).toMatchObject({ value: encode('local'), version: V2 });
  });

  it('a stale in-flight read cannot resurrect a value deleted locally', async () => {
    const http = fakeHttp();
    const cache = new MemoryCache();
    cache.map.set('a', cached('a', 'old', V1));
    const { data, dispatched } = makeData(http, cache);
    vi.mocked(http.getSlot).mockResolvedValueOnce(read('old', V1));
    await data.get('a');
    dispatched.length = 0;
    let finish!: (value: SlotRead) => void;
    vi.mocked(http.getSlot).mockReturnValue(
      new Promise<SlotRead>((resolve) => {
        finish = resolve;
      }),
    );
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    const pendingGet = data.get('a');
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(2));
    await data.delete('a');
    finish(read('remote-old', V1));
    await pendingGet;

    expect(dispatched).toEqual([['a', null]]);
    expect(cache.map.has('a')).toBe(false);
  });

  it('an unavailable cache does not change online delivery or returned bytes', async () => {
    const http = fakeHttp();
    const unavailable = {
      get: vi.fn().mockRejectedValue(new Error('idb down')),
      put: vi.fn().mockRejectedValue(new Error('idb down')),
      delete: vi.fn().mockRejectedValue(new Error('idb down')),
      clear: vi.fn().mockRejectedValue(new Error('idb down')),
      all: vi.fn().mockRejectedValue(new Error('idb down')),
    } as unknown as SlotCache;
    const { data, dispatched } = makeData(http, unavailable as unknown as MemoryCache);
    vi.mocked(http.getSlot).mockResolvedValue(read('network', V1));

    expect(decode(await data.get('a'))).toBe('network');
    expect(dispatched).toEqual([['a', 'network']]);
  });
});

describe('DataApi writes', () => {
  it('updates the cache with the version returned by put and dispatches it', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 2, version: 4 });

    await data.put('c', 'hello');

    expect(cache.map.get('c')?.version).toEqual({ incarnation: 2, version: 4 });
    expect(dispatched).toContainEqual(['c', 'hello']);
  });

  it('does not dispatch an older write response after a newer version was delivered', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('new', V2));
    await data.get('c');
    dispatched.length = 0;
    vi.mocked(http.putSlot).mockResolvedValue(V1);

    await data.put('c', 'older');

    expect(dispatched).toEqual([]);
  });
});
