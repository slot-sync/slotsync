import { afterEach, describe, expect, it, vi } from 'vitest';

import { SlotCache, cacheDatabaseName, getCacheTabId } from '../src/cache.js';
import { SlotSyncError } from '../src/errors.js';
import { Subscriptions, SyncEngine } from '../src/sync.js';

/**
 * Regression coverage for p1 behaviours that previously had none (#43).
 *
 * The suite is behavioural on purpose: every case encodes a decision the p1
 * delivery already made (retry/backoff, cleanup on credential events, cache
 * partition erase, PKCE session handling), so a refactor that silently drops
 * the behaviour fails here even when line coverage stays high.
 */

function emptyStream(): Response {
  return new Response(
    new ReadableStream<Uint8Array>({
      start(controller) {
        controller.close();
      },
    }),
    { headers: { 'Content-Type': 'text/event-stream' } },
  );
}

function makeEngine() {
  const data = {
    refreshSlot: vi.fn().mockResolvedValue(null),
    cachedVersion: vi.fn().mockResolvedValue(null),
    openChangeStream: vi.fn().mockResolvedValue(emptyStream()),
    dropLocal: vi.fn().mockResolvedValue(undefined),
  };
  const subscriptions = new Subscriptions();
  const events = { emit: vi.fn() };
  const engine = new SyncEngine({
    data: data as never,
    subscriptions,
    events: events as never,
    pollInterval: 10_000,
  });
  return { data, subscriptions, events, engine };
}

async function flush(): Promise<void> {
  await vi.advanceTimersByTimeAsync(0);
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('sync engine reconnect decisions', () => {
  it('reconnects immediately when the browser comes back online', async () => {
    vi.useFakeTimers();
    const handlers = new Map<string, () => void>();
    vi.stubGlobal('window', {
      addEventListener: (name: string, callback: () => void) => {
        handlers.set(name, callback);
      },
    });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, events, engine } = makeEngine();

    const unsubscribe = engine.subscribe('a', () => {});
    await flush();
    // The empty stream closed right away: the engine is now backed off with
    // no stream, which is exactly the state a network drop leaves behind.
    expect(data.openChangeStream).toHaveBeenCalledTimes(1);

    handlers.get('online')?.();
    expect(events.emit).toHaveBeenCalledWith('online', undefined);
    await flush();
    expect(data.openChangeStream).toHaveBeenCalledTimes(2);
    unsubscribe();
  });

  it('still opens the change stream when a per-slot refresh fails transiently', async () => {
    vi.stubGlobal('window', { addEventListener: vi.fn() });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, engine } = makeEngine();
    data.refreshSlot.mockRejectedValue(new SlotSyncError('boom', { status: 500 }));

    const unsubscribe = engine.subscribe('a', () => {});
    await vi.waitFor(() => expect(data.openChangeStream).toHaveBeenCalledTimes(1));
    unsubscribe();
  });

  it('stops without opening a stream when the token is rejected (401)', async () => {
    vi.useFakeTimers();
    vi.stubGlobal('window', { addEventListener: vi.fn() });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, engine } = makeEngine();
    data.refreshSlot.mockRejectedValue(new SlotSyncError('unauthorized', { status: 401 }));

    const unsubscribe = engine.subscribe('a', () => {});
    await flush();
    expect(data.openChangeStream).not.toHaveBeenCalled();

    // Terminal: no background reconnect may keep polling with a dead token.
    await vi.advanceTimersByTimeAsync(120_000);
    expect(data.openChangeStream).not.toHaveBeenCalled();
    unsubscribe();
  });

  it('drops a deleted slot from the local cache but ignores unsubscribed sids', async () => {
    vi.stubGlobal('window', { addEventListener: vi.fn() });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, engine } = makeEngine();
    const stream = new ChangeStreamHarness();
    data.openChangeStream.mockImplementation(() => stream.response());

    const unsubscribe = engine.subscribe('a', () => {});
    await vi.waitFor(() => expect(data.openChangeStream).toHaveBeenCalled());
    stream.emit('event: change\ndata: {"sid":"other","op":"delete"}\n\n');
    stream.emit('event: change\ndata: {"sid":"a","op":"delete"}\n\n');
    await vi.waitFor(() => expect(data.dropLocal).toHaveBeenCalledWith('a'));
    expect(data.dropLocal).toHaveBeenCalledTimes(1);
    unsubscribe();
  });
});

/** Minimal controllable SSE body for driving SyncEngine callbacks. */
class ChangeStreamHarness {
  private controller: ReadableStreamDefaultController<Uint8Array> | undefined;

  response(): Promise<Response> {
    return Promise.resolve(
      new Response(
        new ReadableStream<Uint8Array>({
          start: (controller) => {
            this.controller = controller;
          },
        }),
        { headers: { 'Content-Type': 'text/event-stream' } },
      ),
    );
  }

  emit(chunk: string): void {
    this.controller?.enqueue(new TextEncoder().encode(chunk));
  }
}

describe('cache partition lifecycle', () => {
  it('clearScope erases every tab partition discovered through indexedDB.databases()', async () => {
    const deleted: string[] = [];
    const scope = 'client.cid';
    const legacy = cacheDatabaseName(scope);
    const tabA = cacheDatabaseName(scope, 'a');
    const tabB = cacheDatabaseName(scope, 'b');
    const foreign = cacheDatabaseName('other.scope', 'c');

    vi.stubGlobal('indexedDB', {
      databases: () =>
        Promise.resolve([{ name: legacy }, { name: tabA }, { name: tabB }, { name: foreign }]),
      deleteDatabase: (name: string) => {
        deleted.push(name);
        // A blocked deletion must resolve too, otherwise logout can hang on a
        // frozen tab that never closes its connection.
        const request: { onblocked: (() => void) | null; onsuccess: (() => void) | null } = {
          onblocked: null,
          onsuccess: null,
        };
        queueMicrotask(() => request.onblocked?.());
        return request;
      },
    });

    const cache = new SlotCache(cacheDatabaseName(scope, 'own'), { scope });
    await cache.clearScope();

    expect(deleted).toEqual(expect.arrayContaining([legacy, tabA, tabB]));
    expect(deleted).not.toContain(foreign);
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
    expect(deleted).toEqual([cacheDatabaseName(scope, 'own'), cacheDatabaseName(scope)]);
  });

  it('generates a tab id even when crypto.randomUUID is missing', () => {
    const map = new Map<string, string>();
    vi.stubGlobal('window', {
      sessionStorage: {
        getItem: (key: string) => map.get(key) ?? null,
        setItem: (key: string, value: string) => {
          map.set(key, value);
        },
      },
    });
    const original = globalThis.crypto;
    vi.stubGlobal('crypto', { ...original, randomUUID: undefined });

    const id = getCacheTabId();
    expect(id).toBeTruthy();
    expect(getCacheTabId()).toBe(id);
  });
});
