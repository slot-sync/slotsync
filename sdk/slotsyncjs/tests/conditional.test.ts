import { afterEach, describe, expect, it, vi } from 'vitest';
import type { CachedSlot, SlotCache } from '../src/cache.js';
import { DataApi } from '../src/data.js';
import {
  ConvergedError,
  NetworkError,
  RateLimitedError,
  SlotSyncError,
} from '../src/errors.js';
import type { HttpClient } from '../src/http.js';
import type { Value } from '../src/types.js';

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

function decode(value: Value | null): string | null {
  if (value === null) return null;
  return typeof value === 'string' ? value : new TextDecoder().decode(value);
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

function read(value: string, incarnation: number, version: number) {
  return { notModified: false as const, value: encode(value), version: { incarnation, version } };
}

function preconditionFailed(): SlotSyncError {
  return new SlotSyncError('precondition failed', {
    code: 'precondition_failed',
    status: 412,
  });
}

describe('DataApi conditional writes', () => {
  it('retries a 412, re-reads the new value, and increments attempts', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    vi.mocked(http.getSlot)
      .mockResolvedValueOnce(read('old', 1, 1))
      .mockResolvedValueOnce(read('new', 1, 2));
    vi.mocked(http.putSlot)
      .mockRejectedValueOnce(preconditionFailed())
      .mockResolvedValueOnce({ incarnation: 1, version: 3 });
    const seen: Array<[string | null, number]> = [];

    await data.putConditional('s', (old, attempts) => {
      seen.push([decode(old), attempts]);
      return `${decode(old)}-${attempts}`;
    });

    expect(seen).toEqual([
      ['old', 0],
      ['new', 1],
    ]);
    const putCalls = vi.mocked(http.putSlot).mock.calls;
    expect(putCalls[0][2]).toEqual({ ifMatch: '1:1' });
    expect(putCalls[1][2]).toEqual({ ifMatch: '1:2' });
    expect(decode(putCalls[1][1])).toBe('new-1');
    expect(cache.map.get('s')?.version).toEqual({ incarnation: 1, version: 3 });
    expect(dispatched).toContainEqual(['s', 'new-1']);
  });

  it('writes with If-None-Match: * when the slot is absent', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(null);
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 1 });

    await data.putConditional('s', (old, attempts) => {
      expect(old).toBeNull();
      expect(attempts).toBe(0);
      return 'created';
    });

    expect(vi.mocked(http.putSlot).mock.calls[0][2]).toEqual({ ifNoneMatch: '*' });
  });

  it('lets two concurrent conditional creates both finish, with the loser seeing the winner value', async () => {
    const state = new Map<string, { value: Uint8Array; version: { incarnation: number; version: number } }>();
    let initialReads = 0;
    let releaseGate!: () => void;
    const gate = new Promise<void>((resolve) => {
      releaseGate = resolve;
    });

    const getSlot = vi.fn(async (sid: string) => {
      const entry = state.get(sid);
      if (initialReads < 2) {
        initialReads += 1;
        if (initialReads === 2) releaseGate();
        await gate;
      }
      return entry ? { notModified: false as const, value: entry.value, version: entry.version } : null;
    });
    const putSlot = vi.fn(
      async (
        sid: string,
        value: Uint8Array,
        conditions?: { ifMatch?: string; ifNoneMatch?: string },
      ) => {
        const existing = state.get(sid);
        if (conditions?.ifNoneMatch === '*' && existing) throw preconditionFailed();
        if (conditions?.ifMatch) {
          const current = existing ? `${existing.version.incarnation}:${existing.version.version}` : null;
          if (current !== conditions.ifMatch) throw preconditionFailed();
        }
        const version = existing
          ? { incarnation: existing.version.incarnation, version: existing.version.version + 1 }
          : { incarnation: 1, version: 1 };
        state.set(sid, { value: new Uint8Array(value), version });
        return version;
      },
    );
    const deleteSlot = vi.fn();
    const http = { getSlot, putSlot, deleteSlot, listSlots: vi.fn() } as unknown as HttpClient;

    const clientA = makeData(http);
    const clientB = makeData(http);
    const seenA: Array<[string | null, number]> = [];
    const seenB: Array<[string | null, number]> = [];
    const merge = (seen: Array<[string | null, number]>) => (old: Value | null, attempts: number) => {
      const text = decode(old);
      seen.push([text, attempts]);
      return `${text ?? 'empty'}-${attempts}`;
    };

    await Promise.all([
      clientA.data.putConditional('s', merge(seenA)),
      clientB.data.putConditional('s', merge(seenB)),
    ]);

    const allSeen = [...seenA, ...seenB];
    expect(allSeen).toContainEqual([null, 0]);
    expect(allSeen).toContainEqual(['empty-0', 1]);
    expect(state.get('s')?.value).toEqual(encode('empty-0-1'));
    expect(state.get('s')?.version).toEqual({ incarnation: 1, version: 2 });
  });

  it('retries 429 without incrementing attempts', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockRejectedValueOnce(new RateLimitedError(0))
      .mockResolvedValueOnce(read('v', 1, 1));
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });
    const seen: number[] = [];

    await data.putConditional(
      's',
      (old, attempts) => {
        seen.push(attempts);
        return 'x';
      },
      { maxRetries: 1, baseDelayMs: 0, maxDelayMs: 0 },
    );

    expect(seen).toEqual([0]);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
  });

  it('retries a network failure on the write without incrementing attempts', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    vi.mocked(http.putSlot)
      .mockRejectedValueOnce(new NetworkError())
      .mockResolvedValueOnce({ incarnation: 1, version: 2 });
    const seen: number[] = [];

    await data.putConditional(
      's',
      (old, attempts) => {
        seen.push(attempts);
        return 'x';
      },
      { maxRetries: 1, baseDelayMs: 0, maxDelayMs: 0 },
    );

    expect(seen).toEqual([0]);
    expect(http.putSlot).toHaveBeenCalledTimes(2);
  });

  it('throws the original error type when non-conflict retries are exhausted', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockRejectedValue(new NetworkError());

    await expect(
      data.putConditional('s', () => 'x', { maxRetries: 1, baseDelayMs: 0, maxDelayMs: 0 }),
    ).rejects.toBeInstanceOf(NetworkError);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
  });

  it('retries a lost write, then counts the 412 from the retried request as a conflict', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockResolvedValueOnce(read('old', 1, 1))
      .mockResolvedValueOnce(read('new', 1, 2));
    vi.mocked(http.putSlot)
      .mockRejectedValueOnce(new NetworkError())
      .mockRejectedValueOnce(preconditionFailed())
      .mockResolvedValueOnce({ incarnation: 1, version: 3 });
    const seen: Array<[string | null, number]> = [];

    await data.putConditional(
      's',
      (old, attempts) => {
        seen.push([decode(old), attempts]);
        return 'merged';
      },
      { maxRetries: 1, baseDelayMs: 0, maxDelayMs: 0 },
    );

    expect(seen).toEqual([
      ['old', 0],
      ['new', 1],
    ]);
    expect(vi.mocked(http.putSlot).mock.calls[0][2]).toEqual({ ifMatch: '1:1' });
    expect(vi.mocked(http.putSlot).mock.calls[1][2]).toEqual({ ifMatch: '1:1' });
    expect(vi.mocked(http.putSlot).mock.calls[2][2]).toEqual({ ifMatch: '1:2' });
  });

  it('a throwing merge callback aborts without writing', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    const boom = new Error('stop');

    await expect(
      data.putConditional('s', () => {
        throw boom;
      }),
    ).rejects.toBe(boom);
    expect(http.putSlot).not.toHaveBeenCalled();
    expect(dispatched).toEqual([]);
  });

  it('ConvergedError ends without a write or delete', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));

    await expect(
      data.putConditional('s', () => {
        throw new ConvergedError();
      }),
    ).resolves.toBeUndefined();
    await expect(
      data.deleteConditional('s', () => {
        throw new ConvergedError();
      }),
    ).resolves.toBeUndefined();

    expect(http.putSlot).not.toHaveBeenCalled();
    expect(http.deleteSlot).not.toHaveBeenCalled();
  });

  it('does not pass a version to callbacks or return one', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });
    const merge = vi.fn((_old: Value | null, _attempts: number) => 'x');

    const result = await data.putConditional('s', merge);

    expect(result).toBeUndefined();
    expect(merge).toHaveBeenCalledOnce();
    expect(merge.mock.calls[0]).toHaveLength(2);
    expect(merge.mock.calls[0][0]).toBeInstanceOf(Uint8Array);
    expect(merge.mock.calls[0][1]).toBe(0);
  });

  it('delete predicate false re-reads with the same attempts, then deletes', async () => {
    const http = fakeHttp();
    const { cache, data, dispatched } = makeData(http);
    cache.map.set('s', {
      sid: 's',
      version: { incarnation: 1, version: 1 },
      value: encode('a'),
      size: 1,
      updated_at: '2026-12-07T00:00:00Z',
    });
    vi.mocked(http.getSlot)
      .mockResolvedValueOnce(read('a', 1, 1))
      .mockResolvedValueOnce(read('b', 1, 2));
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);
    const seen: Array<[string | null, number]> = [];

    await data.deleteConditional(
      's',
      (old, attempts) => {
        seen.push([decode(old), attempts]);
        return decode(old) === 'b';
      },
      { baseDelayMs: 0, maxDelayMs: 0 },
    );

    expect(seen).toEqual([
      ['a', 0],
      ['b', 0],
    ]);
    expect(vi.mocked(http.deleteSlot).mock.calls[0][1]).toEqual({ ifMatch: '1:2' });
    expect(cache.map.has('s')).toBe(false);
    expect(dispatched).toContainEqual(['s', null]);
  });

  it('delete of an absent slot uses If-None-Match: * and does not short-circuit', async () => {
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(null);
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);

    await data.deleteConditional('s', () => true);

    expect(vi.mocked(http.deleteSlot).mock.calls[0][1]).toEqual({ ifNoneMatch: '*' });
    expect(dispatched).toEqual([]);
  });

  it('a 412 on delete increments attempts and re-runs the predicate on the new value', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockResolvedValueOnce(read('a', 1, 1))
      .mockResolvedValueOnce(read('b', 1, 2));
    vi.mocked(http.deleteSlot).mockRejectedValueOnce(preconditionFailed()).mockResolvedValue(undefined);
    const seen: Array<[string | null, number]> = [];

    await data.deleteConditional('s', (old, attempts) => {
      seen.push([decode(old), attempts]);
      return true;
    });

    expect(seen).toEqual([
      ['a', 0],
      ['b', 1],
    ]);
    const calls = vi.mocked(http.deleteSlot).mock.calls;
    expect(calls[0][1]).toEqual({ ifMatch: '1:1' });
    expect(calls[1][1]).toEqual({ ifMatch: '1:2' });
  });

  it('a throwing predicate aborts without deleting', async () => {
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    const boom = new Error('stop');

    await expect(
      data.deleteConditional('s', () => {
        throw boom;
      }),
    ).rejects.toBe(boom);
    expect(http.deleteSlot).not.toHaveBeenCalled();
  });
});

describe('DataApi retry scheduling', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('backs off exponentially between transient read retries', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockRejectedValueOnce(new NetworkError())
      .mockRejectedValueOnce(new NetworkError())
      .mockResolvedValueOnce(read('v', 1, 1));
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });

    const pending = data.putConditional('s', () => 'x', {
      maxRetries: 3,
      baseDelayMs: 100,
      maxDelayMs: 1_000,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(http.getSlot).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(99);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(2);

    await vi.advanceTimersByTimeAsync(199);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(3);

    await pending;
    expect(http.putSlot).toHaveBeenCalledTimes(1);
  });

  it('caps the exponential backoff at maxDelayMs', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockRejectedValueOnce(new NetworkError())
      .mockRejectedValueOnce(new NetworkError())
      .mockRejectedValueOnce(new NetworkError())
      .mockResolvedValueOnce(read('v', 1, 1));
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });

    const pending = data.putConditional('s', () => 'x', {
      maxRetries: 3,
      baseDelayMs: 100,
      maxDelayMs: 150,
    });
    await vi.advanceTimersByTimeAsync(100);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(149);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(3);
    await vi.advanceTimersByTimeAsync(149);
    expect(http.getSlot).toHaveBeenCalledTimes(3);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(4);

    await pending;
    expect(http.putSlot).toHaveBeenCalledTimes(1);
  });

  it('waits for Retry-After when it exceeds the exponential delay, otherwise uses the exponential delay', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockRejectedValueOnce(new RateLimitedError(2))
      .mockRejectedValueOnce(new RateLimitedError(0.01))
      .mockResolvedValueOnce(read('v', 1, 1));
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 2 });

    const pending = data.putConditional('s', () => 'x', {
      maxRetries: 3,
      baseDelayMs: 100,
      maxDelayMs: 5_000,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(http.getSlot).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(1_999);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(2);

    await vi.advanceTimersByTimeAsync(199);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(3);

    await pending;
    expect(http.putSlot).toHaveBeenCalledTimes(1);
  });

  it('gives up after maxRetries transient failures with the last error', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockRejectedValue(new NetworkError());

    const outcome = data
      .putConditional('s', () => 'x', { maxRetries: 2, baseDelayMs: 10, maxDelayMs: 100 })
      .catch((caught: unknown) => caught);
    await vi.advanceTimersByTimeAsync(0);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(10);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(19);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(3);

    expect(await outcome).toBeInstanceOf(NetworkError);
    expect(http.getSlot).toHaveBeenCalledTimes(3);
    expect(http.putSlot).not.toHaveBeenCalled();
  });

  it('does not retry non-transient errors and does not sleep before throwing them', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    vi.mocked(http.putSlot).mockRejectedValue(
      new SlotSyncError('server error', { code: 'server_error', status: 500 }),
    );

    await expect(
      data.putConditional('s', () => 'x', { maxRetries: 3, baseDelayMs: 100, maxDelayMs: 1_000 }),
    ).rejects.toMatchObject({ status: 500 });
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    expect(http.putSlot).toHaveBeenCalledTimes(1);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('retries conflicts beyond the transient retry budget without sleeping', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    for (let i = 0; i < 5; i += 1) {
      vi.mocked(http.putSlot).mockRejectedValueOnce(preconditionFailed());
    }
    vi.mocked(http.putSlot).mockResolvedValue({ incarnation: 1, version: 9 });
    const seen: number[] = [];

    await data.putConditional(
      's',
      (_old, attempts) => {
        seen.push(attempts);
        return 'x';
      },
      { maxRetries: 0, baseDelayMs: 1_000, maxDelayMs: 5_000 },
    );

    expect(seen).toEqual([0, 1, 2, 3, 4, 5]);
    expect(http.putSlot).toHaveBeenCalledTimes(6);
    expect(vi.getTimerCount()).toBe(0);
    expect(dispatched).toEqual([['s', 'x']]);
    expect(http.getSlot).toHaveBeenCalledTimes(6);
  });

  it('a lost conditional write is retried after the transient backoff with the same conditions', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data, dispatched } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('v', 1, 1));
    vi.mocked(http.putSlot)
      .mockRejectedValueOnce(new NetworkError())
      .mockResolvedValueOnce({ incarnation: 1, version: 2 });

    const pending = data.putConditional('s', () => 'x', {
      maxRetries: 2,
      baseDelayMs: 50,
      maxDelayMs: 100,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(http.putSlot).toHaveBeenCalledTimes(1);
    expect(vi.mocked(http.putSlot).mock.calls[0][2]).toEqual({ ifMatch: '1:1' });

    await vi.advanceTimersByTimeAsync(49);
    expect(http.putSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.putSlot).toHaveBeenCalledTimes(2);
    expect(vi.mocked(http.putSlot).mock.calls[1][2]).toEqual({ ifMatch: '1:1' });

    await pending;
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    expect(dispatched).toEqual([['s', 'x']]);
  });

  it('backs off exponentially while a delete predicate keeps returning false', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot).mockResolvedValue(read('a', 1, 1));
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);
    const predicate = vi.fn((_old: Value | null, _attempts: number) => predicate.mock.calls.length >= 4);

    const pending = data.deleteConditional('s', predicate, {
      baseDelayMs: 100,
      maxDelayMs: 150,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(predicate).toHaveBeenCalledTimes(1);
    expect(http.getSlot).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(99);
    expect(predicate).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(predicate).toHaveBeenCalledTimes(2);

    await vi.advanceTimersByTimeAsync(149);
    expect(predicate).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(predicate).toHaveBeenCalledTimes(3);

    await vi.advanceTimersByTimeAsync(149);
    expect(predicate).toHaveBeenCalledTimes(3);
    await vi.advanceTimersByTimeAsync(1);
    expect(predicate).toHaveBeenCalledTimes(4);

    await pending;
    expect(predicate.mock.calls.map((call) => call[1])).toEqual([0, 0, 0, 0]);
    expect(http.deleteSlot).toHaveBeenCalledTimes(1);
    expect(http.deleteSlot).toHaveBeenCalledWith('s', { ifMatch: '1:1' });
  });

  it('a delete predicate that waits through transients still deletes with the latest version', async () => {
    vi.useFakeTimers();
    const http = fakeHttp();
    const { data } = makeData(http);
    vi.mocked(http.getSlot)
      .mockRejectedValueOnce(new RateLimitedError(1))
      .mockResolvedValueOnce(read('a', 1, 1))
      .mockResolvedValueOnce(read('b', 1, 2));
    vi.mocked(http.deleteSlot).mockResolvedValue(undefined);
    const predicate = vi.fn((old: Value | null, _attempts: number) => decode(old) === 'b');

    const pending = data.deleteConditional('s', predicate, {
      maxRetries: 1,
      baseDelayMs: 50,
      maxDelayMs: 100,
    });
    await vi.advanceTimersByTimeAsync(0);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(999);
    expect(http.getSlot).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    expect(predicate).toHaveBeenCalledTimes(1);

    // First false predicate sleeps baseDelayMs (50) before re-reading.
    await vi.advanceTimersByTimeAsync(49);
    expect(http.getSlot).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(http.getSlot).toHaveBeenCalledTimes(3);
    expect(predicate).toHaveBeenCalledTimes(2);

    await pending;
    expect(http.deleteSlot).toHaveBeenCalledWith('s', { ifMatch: '1:2' });
  });
});
