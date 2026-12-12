import { describe, expect, it, vi } from 'vitest';
import type { CachedSlot, SlotCache } from '../src/cache.js';
import { DataApi } from '../src/data.js';
import type { HttpClient } from '../src/http.js';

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

function fakeHttp() {
  return {
    getSlot: vi.fn(),
    putSlot: vi.fn(),
    deleteSlot: vi.fn(),
    listSlots: vi.fn(),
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

describe('DataApi', () => {
  it('returns a cached value immediately and dispatches the refreshed value', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('a', {
      sid: 'a',
      version: { incarnation: 1, version: 1 },
      value: encode('old'),
      size: 3,
      updated_at: '2026-12-07T00:00:00Z',
    });
    vi.mocked(http.getSlot).mockResolvedValue({
      value: encode('new'),
      version: { incarnation: 1, version: 2 },
    });

    expect(decode(await data.get('a'))).toBe('old');
    await vi.waitFor(() => expect(dispatched).toContainEqual(['a', 'new']));
    expect(cache.map.get('a')?.version).toEqual({ incarnation: 1, version: 2 });
  });

  it('fetches from the network and caches when no value is cached', async () => {
    const http = fakeHttp();
    const { cache, data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue({
      value: encode('network'),
      version: { incarnation: 7, version: 1 },
    });

    expect(decode(await data.get('b'))).toBe('network');
    expect(cache.map.get('b')?.version).toEqual({ incarnation: 7, version: 1 });
  });

  it('updates the cache with the version returned by put and dispatches it', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 2, version: 4 });

    await data.put('c', 'hello');

    expect(cache.map.get('c')?.version).toEqual({ incarnation: 2, version: 4 });
    expect(dispatched).toContainEqual(['c', 'hello']);
  });

  it('clears the cache and dispatches null on delete', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('d', {
      sid: 'd',
      version: { incarnation: 1, version: 1 },
      value: encode('gone'),
      size: 4,
      updated_at: '2026-12-07T00:00:00Z',
    });
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    await data.delete('d');

    expect(cache.map.has('d')).toBe(false);
    expect(dispatched).toContainEqual(['d', null]);
  });
});
