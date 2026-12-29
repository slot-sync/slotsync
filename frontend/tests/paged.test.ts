import { describe, expect, it, vi } from 'vitest';

import { PagedList, type Page } from '../src/lib/paged.svelte.js';

function source(total: number) {
  const calls: Array<[number, number]> = [];
  const fetcher = vi.fn(async (start: number, end: number): Promise<Page<number>> => {
    calls.push([start, end]);
    return {
      items: Array.from({ length: Math.max(0, Math.min(end, total) - start) }, (_, i) => start + i),
      total,
    };
  });
  return { calls, fetcher };
}

describe('PagedList', () => {
  it('loads only the first window on the initial load, never 0:total', async () => {
    const { calls, fetcher } = source(120);
    const pager = new PagedList(fetcher);

    await pager.loadMore();

    expect(calls).toEqual([[0, 50]]);
    expect(pager.items).toHaveLength(50);
    expect(pager.total).toBe(120);
    expect(pager.done).toBe(false);
  });

  it('loads further windows on demand and stops at total', async () => {
    const { calls, fetcher } = source(120);
    const pager = new PagedList(fetcher);

    await pager.loadMore();
    await pager.loadMore();
    await pager.loadMore();

    expect(calls).toEqual([
      [0, 50],
      [50, 100],
      [100, 150],
    ]);
    expect(pager.items).toHaveLength(120);
    expect(pager.done).toBe(true);

    await pager.loadMore();
    expect(calls).toHaveLength(3);
  });

  it('marks an empty list as done after one request', async () => {
    const { calls, fetcher } = source(0);
    const pager = new PagedList(fetcher);

    await pager.loadMore();

    expect(calls).toEqual([[0, 50]]);
    expect(pager.items).toEqual([]);
    expect(pager.done).toBe(true);
  });

  it('does not issue a second request while one is in flight', async () => {
    let release: ((page: Page<number>) => void) | undefined;
    const fetcher = vi.fn(
      () =>
        new Promise<Page<number>>((resolve) => {
          release = resolve;
        }),
    );
    const pager = new PagedList(fetcher);

    const first = pager.loadMore();
    await pager.loadMore();
    expect(fetcher).toHaveBeenCalledTimes(1);

    release?.({ items: [1], total: 1 });
    await first;
    expect(pager.done).toBe(true);
  });

  it('reload restarts from the first window after a row action', async () => {
    const { calls, fetcher } = source(80);
    const pager = new PagedList(fetcher);

    await pager.loadMore();
    await pager.loadMore();
    await pager.reload();

    expect(calls).toEqual([
      [0, 50],
      [50, 100],
      [0, 50],
    ]);
    expect(pager.items).toHaveLength(50);
  });

  it('surfaces a fetch failure and can retry', async () => {
    const fetcher = vi
      .fn()
      .mockRejectedValueOnce(new Error('boom'))
      .mockResolvedValueOnce({ items: [1], total: 1 });
    const pager = new PagedList(fetcher, (cause) => (cause as Error).message);

    await pager.loadMore();
    expect(pager.error).toBe('boom');
    expect(pager.loading).toBe(false);

    await pager.loadMore();
    expect(pager.error).toBeNull();
    expect(pager.items).toEqual([1]);
  });
});
