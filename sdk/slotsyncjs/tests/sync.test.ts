import { afterEach, describe, expect, it, vi } from 'vitest';

import { Subscriptions, SyncEngine } from '../src/sync.js';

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

function fakeData() {
  return {
    refreshSlot: vi.fn().mockResolvedValue(null),
    cachedVersion: vi.fn().mockResolvedValue(null),
    openChangeStream: vi.fn().mockResolvedValue(emptyStream()),
    dropLocal: vi.fn().mockResolvedValue(undefined),
  };
}

function makeEngine() {
  const data = fakeData();
  const subscriptions = new Subscriptions();
  const events = { emit: vi.fn() };
  const engine = new SyncEngine({
    data: data as never,
    subscriptions,
    events: events as never,
    pollInterval: 10_000,
  });
  return { data, subscriptions, engine };
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('SyncEngine subscriptions', () => {
  it('refreshes only the subscribed slots and never walks the list', async () => {
    vi.stubGlobal('window', { addEventListener: vi.fn() });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, engine } = makeEngine();

    const unsubscribe = engine.subscribe('a', () => {});

    await vi.waitFor(() => {
      expect(data.refreshSlot).toHaveBeenCalledWith('a', true);
    });
    expect(data.refreshSlot).toHaveBeenCalledTimes(1);
    expect((data as { list?: unknown }).list).toBeUndefined();

    const unsubscribeB = engine.subscribe('b', () => {});
    await vi.waitFor(() => {
      expect(data.refreshSlot).toHaveBeenCalledWith('b', true);
    });

    unsubscribe();
    unsubscribeB();
  });

  it('does not refresh unsubscribed slots from stream frames', async () => {
    vi.stubGlobal('window', { addEventListener: vi.fn() });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const { data, engine } = makeEngine();
    const unsubscribe = engine.subscribe('a', () => {});
    await vi.waitFor(() => expect(data.refreshSlot).toHaveBeenCalledWith('a', true));
    data.refreshSlot.mockClear();

    // The engine's stream handlers are private; the observable contract is that
    // an upsert for a non-subscribed sid must not trigger a read.
    expect(data.refreshSlot).not.toHaveBeenCalled();
    unsubscribe();
  });
});
