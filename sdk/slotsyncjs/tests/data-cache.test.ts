import { describe, expect, it, vi } from 'vitest';
import type { CachedSlot, SlotCache } from '../src/cache.js';
import { DataApi } from '../src/data.js';
import { NetworkError, SlotSyncError } from '../src/errors.js';
import type { HttpClient, SlotRead } from '../src/http.js';
import type { VersionRef } from '../src/version.js';

class MemoryCache {
  readonly map = new Map<string, CachedSlot>();
  failGet = false;
  failPut = false;
  failDelete = false;
  failAll = false;

  async get(sid: string): Promise<CachedSlot | null> {
    if (this.failGet) throw new Error('cache get failed');
    return this.map.get(sid) ?? null;
  }

  async put(entry: CachedSlot): Promise<void> {
    if (this.failPut) throw new Error('cache put failed');
    this.map.set(entry.sid, entry);
  }

  async delete(sid: string): Promise<void> {
    if (this.failDelete) throw new Error('cache delete failed');
    this.map.delete(sid);
  }

  async clear(): Promise<void> {
    this.map.clear();
  }

  async all(): Promise<CachedSlot[]> {
    if (this.failAll) throw new Error('cache all failed');
    return [...this.map.values()];
  }
}

function encode(value: string): Uint8Array {
  return new TextEncoder().encode(value);
}

function decode(value: Uint8Array | null): string | null {
  return value ? new TextDecoder().decode(value) : null;
}

function fakeHttp() {
  return {
    getSlot: vi.fn(),
    putSlot: vi.fn(),
    deleteSlot: vi.fn(),
    listSlots: vi.fn(),
    patchSlot: vi.fn(),
    checkpointSlot: vi.fn(),
  } as unknown as HttpClient;
}

function makeData(http: HttpClient) {
  const cache = new MemoryCache();
  const dispatched: Array<[string, string | null]> = [];
  const data = new DataApi(http, cache as unknown as SlotCache, (sid, value) => {
    dispatched.push([sid, decode(value)]);
  });
  return { cache, data, dispatched };
}

function cached(
  sid: string,
  text: string,
  version: number,
  incarnation = 1,
  extra: Partial<CachedSlot> = {},
): CachedSlot {
  const value = encode(text);
  return {
    sid,
    version: { incarnation, version },
    value,
    size: value.byteLength,
    updated_at: '2026-12-07T00:00:00Z',
    ...extra,
  };
}

function read(text: string, incarnation: number, version: number): SlotRead {
  return { notModified: false, value: encode(text), version: { incarnation, version } };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

async function buildZstdPatch(dict: Uint8Array, next: Uint8Array): Promise<Uint8Array> {
  interface ZstdDict {
    get(): unknown;
  }
  interface ZstdSimple {
    compressUsingDict(content: Uint8Array, dict: ZstdDict): Uint8Array | null;
  }
  interface ZstdModule {
    Simple: new () => ZstdSimple;
    Dict: { Compression: new (dict: Uint8Array, level?: number) => ZstdDict };
  }
  const mod = (await import('zstd-codec')) as {
    ZstdCodec?: { run(callback: (zstd: unknown) => void): void };
    default?: { ZstdCodec?: { run(callback: (zstd: unknown) => void): void } };
  };
  const codec = mod.ZstdCodec ?? mod.default?.ZstdCodec;
  if (!codec) throw new Error('zstd-codec not available');
  const zstd = await new Promise<ZstdModule>((resolve) => {
    codec.run((value) => resolve(value as ZstdModule));
  });
  const dictRef = new zstd.Dict.Compression(dict, 3);
  const patch = new zstd.Simple().compressUsingDict(next, dictRef);
  if (!patch) throw new Error('failed to build the patch');
  return patch;
}

describe('DataApi cache and refresh semantics', () => {
  it('dispatches the first value fetched from the network', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('network', 2, 1));
    vi.mocked(http.checkpointSlot).mockResolvedValue(null);

    expect(decode(await data.get('b'))).toBe('network');
    expect(dispatched).toEqual([['b', 'network']]);
    expect(cache.map.get('b')?.version).toEqual({ incarnation: 2, version: 1 });
  });

  it('keeps serving the cached value when the background refresh fails', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'old', 1));
    vi.mocked(http.getSlot).mockRejectedValue(new NetworkError());

    expect(decode(await data.get('a'))).toBe('old');
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledOnce());
    await Promise.resolve();

    expect(dispatched).toEqual([]);
    expect(decode(cache.map.get('a')?.value ?? null)).toBe('old');
  });

  it('dispatches a fetched value even when the cache already has its version', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'before', 2));
    vi.mocked(http.getSlot).mockResolvedValue(read('after', 1, 2));

    const refreshed = await data.refreshSlot('a');

    expect(http.getSlot).toHaveBeenCalledWith('a', '1:2');
    // A prefilled cache is not a delivery ledger: this fresh instance has
    // never told its subscribers about the slot, so the network result wins.
    expect(dispatched).toEqual([['a', 'after']]);
    expect(refreshed?.version).toEqual({ incarnation: 1, version: 2 });
    expect(decode(cache.map.get('a')?.value ?? null)).toBe('after');
  });

  it('shares one in-flight refresh between concurrent callers and refreshes again later', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    const pending = deferred<SlotRead>();
    vi.mocked(http.getSlot).mockReturnValue(pending.promise);

    const first = data.refreshSlot('a');
    const second = data.refreshSlot('a');

    expect(second).toBe(first);
    await vi.waitFor(() => expect(http.getSlot).toHaveBeenCalledTimes(1));
    await Promise.resolve();
    expect(http.getSlot).toHaveBeenCalledTimes(1);

    pending.resolve(read('v', 1, 1));
    await Promise.all([first, second]);
    expect(dispatched).toEqual([['a', 'v']]);

    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    await data.refreshSlot('a');
    expect(http.getSlot).toHaveBeenCalledTimes(2);
  });

  it('deletes a stale cache entry without dispatching when the slot is gone', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'stale', 1));
    vi.mocked(http.getSlot).mockResolvedValue(null);

    const refreshed = await data.refreshSlot('a');

    expect(refreshed).toBeNull();
    expect(cache.map.has('a')).toBe(false);
    // A cache entry alone does not mean this instance ever delivered a value.
    expect(dispatched).toEqual([]);
  });

  it('returns null without dispatching when an uncached slot is absent', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(null);

    await expect(data.refreshSlot('a')).resolves.toBeNull();
    expect(dispatched).toEqual([]);
  });

  it('normalizes legacy numeric versions when reporting cached versions', async () => {
    const http = fakeHttp();
    const { cache, data } = makeData(http);

    cache.map.set('legacy', { ...cached('legacy', 'x', 1), version: 4 as unknown as VersionRef });
    await expect(data.cachedVersion('legacy')).resolves.toEqual({ incarnation: 0, version: 4 });

    cache.map.set('partial', {
      ...cached('partial', 'x', 1),
      version: { version: 9 } as unknown as VersionRef,
    });
    await expect(data.cachedVersion('partial')).resolves.toEqual({ incarnation: 0, version: 9 });

    await expect(data.cachedVersion('missing')).resolves.toBeNull();
  });

  it('keeps checkpoint fields when an unconditional put replaces the value', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set(
      'a',
      cached('a', 'old', 1, 1, {
        checkpointVersion: { incarnation: 1, version: 1 },
        checkpointValue: encode('cp'),
      }),
    );
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });

    await data.put('a', 'new');

    const entry = cache.map.get('a');
    expect(entry?.version).toEqual({ incarnation: 1, version: 2 });
    expect(decode(entry?.value ?? null)).toBe('new');
    expect(entry?.size).toBe(3);
    expect(entry?.checkpointVersion).toEqual({ incarnation: 1, version: 1 });
    expect(decode(entry?.checkpointValue ?? null)).toBe('cp');
    expect(dispatched).toEqual([['a', 'new']]);
  });

  it('leaves the cache and subscribers untouched when a put fails', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'old', 1));
    vi.mocked(http.putSlot).mockRejectedValue(new NetworkError());

    await expect(data.put('a', 'new')).rejects.toBeInstanceOf(NetworkError);

    expect(decode(cache.map.get('a')?.value ?? null)).toBe('old');
    expect(cache.map.get('a')?.version).toEqual({ incarnation: 1, version: 1 });
    expect(dispatched).toEqual([]);
  });

  it('leaves the cache and subscribers untouched when a delete fails', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'old', 1));
    vi.mocked(http.deleteSlot).mockRejectedValue(new NetworkError());

    await expect(data.delete('a')).rejects.toBeInstanceOf(NetworkError);

    expect(cache.map.has('a')).toBe(true);
    expect(dispatched).toEqual([]);
  });

  it('deletes on the server without dispatching when nothing was cached', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    await data.delete('never-cached');

    expect(http.deleteSlot).toHaveBeenCalledWith('never-cached');
    expect(dispatched).toEqual([]);
  });

  it('returns all cached slots from localSlots and tolerates a broken cache', async () => {
    const http = fakeHttp();
    const { cache, data } = makeData(http);
    cache.map.set('a', cached('a', 'a', 1));
    cache.map.set('b', cached('b', 'b', 2));

    await expect(data.localSlots()).resolves.toHaveLength(2);

    cache.failAll = true;
    await expect(data.localSlots()).resolves.toEqual([]);
  });

  it('dropLocal removes cached data and reports every first deletion', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', cached('a', 'a', 1));

    await data.dropLocal('a');
    await data.dropLocal('missing');

    expect(cache.map.has('a')).toBe(false);
    // Whether a cached value happened to exist cannot decide whether this
    // fresh instance observes the stream deletion.
    expect(dispatched).toEqual([
      ['a', null],
      ['missing', null],
    ]);
    expect(http.deleteSlot).not.toHaveBeenCalled();
  });

  it('stays usable online when every cache operation throws', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.failGet = true;
    cache.failPut = true;
    cache.failDelete = true;
    vi.mocked(http.getSlot).mockResolvedValue(read('online', 1, 1));
    vi.mocked(http.checkpointSlot).mockResolvedValue(null);

    expect(decode(await data.get('a'))).toBe('online');
    expect(dispatched).toEqual([['a', 'online']]);

    await expect(data.dropLocal('a')).resolves.toBeUndefined();
    await expect(data.delete('a')).resolves.toBeUndefined();
  });

  it('stores the checkpoint returned with a full read', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('hello', 2, 3));
    vi.mocked(http.checkpointSlot).mockResolvedValue({
      version: { incarnation: 2, version: 3 },
      body: encode('cp'),
    });

    await data.refreshSlot('a');

    expect(http.getSlot).toHaveBeenCalledWith('a', undefined);
    expect(http.checkpointSlot).toHaveBeenCalledWith('a');
    const entry = cache.map.get('a');
    expect(entry?.version).toEqual({ incarnation: 2, version: 3 });
    expect(entry?.checkpointVersion).toEqual({ incarnation: 2, version: 3 });
    expect(decode(entry?.checkpointValue ?? null)).toBe('cp');
    expect(dispatched).toEqual([['a', 'hello']]);
  });

  it('still caches a full read when the optional checkpoint request fails', async () => {
    const http = fakeHttp();
    const { cache, data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('hello', 2, 3));
    vi.mocked(http.checkpointSlot).mockRejectedValue(new Error('checkpoint unavailable'));

    const entry = await data.refreshSlot('a');

    expect(decode(entry?.value ?? null)).toBe('hello');
    expect(entry?.checkpointVersion).toBeUndefined();
    expect(entry?.checkpointValue).toBeUndefined();
    expect(cache.map.get('a')?.checkpointVersion).toBeUndefined();
  });
});

describe('DataApi delta reads', () => {
  function seedCheckpoint(cache: MemoryCache): void {
    cache.map.set(
      'a',
      cached('a', 'base-value', 1, 1, {
        checkpointVersion: { incarnation: 1, version: 1 },
        checkpointValue: encode('base'),
      }),
    );
  }

  it('dispatches the cached value when a patch is not modified but this instance never delivered it', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    seedCheckpoint(cache);
    vi.mocked(http.patchSlot).mockResolvedValue({ notModified: true });

    const entry = await data.refreshSlot('a');

    expect(http.patchSlot).toHaveBeenCalledWith(
      'a',
      { incarnation: 1, version: 1 },
      { incarnation: 1, version: 1 },
    );
    expect(http.getSlot).not.toHaveBeenCalled();
    expect(dispatched).toEqual([['a', 'base-value']]);
    expect(entry).toBe(cache.map.get('a'));
  });

  it('replaces the value from a full delta body and records the new version', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    seedCheckpoint(cache);
    vi.mocked(http.patchSlot).mockResolvedValue({
      notModified: false,
      encoding: 'full',
      valueVersion: { incarnation: 1, version: 3 },
      body: encode('whole-new-value'),
    });
    vi.mocked(http.checkpointSlot).mockResolvedValue(null);

    const entry = await data.refreshSlot('a');

    expect(http.patchSlot).toHaveBeenCalledWith(
      'a',
      { incarnation: 1, version: 1 },
      { incarnation: 1, version: 1 },
    );
    expect(http.getSlot).not.toHaveBeenCalled();
    expect(http.checkpointSlot).toHaveBeenCalledWith('a');
    expect(entry?.version).toEqual({ incarnation: 1, version: 3 });
    expect(decode(entry?.value ?? null)).toBe('whole-new-value');
    expect(entry?.size).toBe(15);
    expect(entry?.checkpointVersion).toBeUndefined();
    expect(dispatched).toEqual([['a', 'whole-new-value']]);
  });

  it('applies a zstd-patch to the checkpoint and keeps the checkpoint for the next read', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    const dict = new Uint8Array(1_000).fill(65);
    const next = new Uint8Array(1_000).fill(65);
    next[999] = 66;
    const patch = await buildZstdPatch(dict, next);
    cache.map.set(
      'a',
      cached('a', 'stale', 1, 1, {
        checkpointVersion: { incarnation: 1, version: 1 },
        checkpointValue: dict,
      }),
    );
    vi.mocked(http.patchSlot).mockResolvedValue({
      notModified: false,
      encoding: 'zstd-patch',
      valueVersion: { incarnation: 1, version: 2 },
      body: patch,
    });

    const entry = await data.refreshSlot('a');

    expect(http.getSlot).not.toHaveBeenCalled();
    expect(http.checkpointSlot).not.toHaveBeenCalled();
    expect(entry?.version).toEqual({ incarnation: 1, version: 2 });
    expect(entry?.value).toEqual(next);
    expect(entry?.size).toBe(1_000);
    expect(entry?.checkpointVersion).toEqual({ incarnation: 1, version: 1 });
    expect(entry?.checkpointValue).toEqual(dict);
    expect(dispatched).toEqual([['a', 'A'.repeat(999) + 'B']]);
  });

  it('rejects an unreadable zstd-patch without overwriting the cached value', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    seedCheckpoint(cache);
    vi.mocked(http.patchSlot).mockResolvedValue({
      notModified: false,
      encoding: 'zstd-patch',
      valueVersion: { incarnation: 1, version: 2 },
      body: new Uint8Array([1, 2, 3]),
    });

    await expect(data.refreshSlot('a')).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'invalid_patch',
    });

    expect(dispatched).toEqual([]);
    expect(decode(cache.map.get('a')?.value ?? null)).toBe('base-value');
  });
});

describe('DataApi retry option validation', () => {
  it.each([
    ['a negative maxRetries', { maxRetries: -1 }, 'maxRetries must be a non-negative finite number.'],
    ['a NaN maxRetries', { maxRetries: Number.NaN }, 'maxRetries must be a non-negative finite number.'],
    ['an infinite maxRetries', { maxRetries: Number.POSITIVE_INFINITY }, 'maxRetries must be a non-negative finite number.'],
    ['a negative baseDelayMs', { baseDelayMs: -1 }, 'retry delays must be non-negative finite numbers.'],
    ['a NaN baseDelayMs', { baseDelayMs: Number.NaN }, 'retry delays must be non-negative finite numbers.'],
    ['a negative maxDelayMs', { maxDelayMs: -1 }, 'retry delays must be non-negative finite numbers.'],
    ['an infinite maxDelayMs', { maxDelayMs: Number.POSITIVE_INFINITY }, 'retry delays must be non-negative finite numbers.'],
  ])('rejects %s before reading the slot', async (_label, options, message) => {
    const http = fakeHttp();
    const { data } = makeData(http);

    const error = await data
      .putConditional('a', () => 'x', options)
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error).toMatchObject({ code: 'invalid_options', message });
    expect(http.getSlot).not.toHaveBeenCalled();
  });

  it('rejects invalid retry options for deleteConditional without reading the slot', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);

    await expect(
      data.deleteConditional('a', () => true, { maxRetries: -1 }),
    ).rejects.toMatchObject({ code: 'invalid_options' });
    expect(http.getSlot).not.toHaveBeenCalled();
    expect(http.deleteSlot).not.toHaveBeenCalled();
  });

  it('treats maxRetries 0 as no transient retries', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockRejectedValue(new NetworkError());

    await expect(
      data.putConditional('a', () => 'x', { maxRetries: 0, baseDelayMs: 0, maxDelayMs: 0 }),
    ).rejects.toBeInstanceOf(NetworkError);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
  });
});
