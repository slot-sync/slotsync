import { afterEach, describe, expect, it, vi } from 'vitest';

import { SlotCache, cacheDatabaseName, getCacheTabId } from '../src/cache.js';

/**
 * Regression coverage for the p1 behaviours that were not asserted on `main`
 * at merge-base 0109634 (#43). Existing suites already cover online reconnect,
 * transient refresh failure, terminal 401 handling, delete-frame routing and
 * scope partition discovery (sync-engine.test.ts / cache.test.ts), so those
 * cases are intentionally not repeated here.
 */

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('cache partition lifecycle', () => {
  it('resolves clearScope when a partition delete is blocked', async () => {
    vi.useFakeTimers();
    const deleted: string[] = [];
    const scope = 'client.cid';
    vi.stubGlobal('indexedDB', {
      deleteDatabase: (name: string) => {
        deleted.push(name);
        // Only onblocked fires: logout must not wait for onsuccess from a
        // frozen tab that never releases its connection.
        const request: { onblocked: (() => void) | null; onsuccess: (() => void) | null } = {
          onblocked: null,
          onsuccess: null,
        };
        queueMicrotask(() => request.onblocked?.());
        return request;
      },
    });

    const cache = new SlotCache(cacheDatabaseName(scope, 'own'), { scope });
    const settled = Promise.race([
      cache.clearScope().then(() => 'resolved' as const),
      new Promise<'bounded wait expired'>((resolve) => {
        setTimeout(() => resolve('bounded wait expired'), 1_000);
      }),
    ]);
    await vi.advanceTimersByTimeAsync(1_000);

    // a regression that waits for onsuccess fails this assertion instead of
    // hanging the whole test file.
    expect(await settled).toBe('resolved');
    expect([...deleted].sort()).toEqual(
      [cacheDatabaseName(scope, 'own'), cacheDatabaseName(scope)].sort(),
    );
  });

  it('still erases the known partitions when databases() is unavailable', async () => {
    const deleted: string[] = [];
    const scope = 'client.cid';
    vi.stubGlobal('indexedDB', {
      deleteDatabase: (name: string) => {
        deleted.push(name);
        const request: { onsuccess: (() => void) | null } = { onsuccess: null };
        queueMicrotask(() => request.onsuccess?.());
        return request;
      },
    });

    await new SlotCache(cacheDatabaseName(scope, 'own'), { scope }).clearScope();
    expect([...deleted].sort()).toEqual(
      [cacheDatabaseName(scope, 'own'), cacheDatabaseName(scope)].sort(),
    );
  });

  it('generates a stable tab id when crypto.randomUUID is unavailable', () => {
    const map = new Map<string, string>();
    vi.stubGlobal('window', {
      sessionStorage: {
        getItem: (key: string) => map.get(key) ?? null,
        setItem: (key: string, value: string) => {
          map.set(key, value);
        },
      },
    });
    // Crypto members live on the prototype, so a spread would only carry the
    // own property below; getCacheTabId() only probes randomUUID, so a minimal
    // literal with that probe undefined is sufficient.
    vi.stubGlobal('crypto', { randomUUID: undefined });

    const id = getCacheTabId();
    expect(id).toBeTruthy();
    expect(getCacheTabId()).toBe(id);
  });
});
