import { afterEach, describe, expect, it, vi } from 'vitest';

import { CidDeletedError, NetworkError, ScopeDeniedError, SlotSyncError } from '../src/errors.js';
import { Subscriptions, SyncEngine } from '../src/sync.js';
import { compareVersions } from '../src/version.js';

const encoder = new TextEncoder();

interface ControlledStream {
  response: Response;
  state: { cancelled: boolean };
  send(chunk: string): void;
  close(): void;
}

/** An SSE response whose frames and end-of-stream are driven by the test. */
function controlledStream(): ControlledStream {
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const state = { cancelled: false };
  const body = new ReadableStream<Uint8Array>({
    start(source) {
      controller = source;
    },
    cancel() {
      state.cancelled = true;
    },
  });
  return {
    response: new Response(body, { headers: { 'Content-Type': 'text/event-stream' } }),
    state,
    send(chunk: string) {
      controller.enqueue(encoder.encode(chunk));
    },
    close() {
      controller.close();
    },
  };
}

function upsertFrame(sid: string, version: number, incarnation = 0): string {
  return `event: change\ndata: ${JSON.stringify({ op: 'upsert', sid, version, incarnation })}\n\n`;
}

function deleteFrame(sid: string): string {
  return `event: change\ndata: ${JSON.stringify({ op: 'delete', sid })}\n\n`;
}

function fakeData() {
  return {
    refreshSlot: vi.fn().mockResolvedValue(null),
    shouldRefresh: vi.fn().mockReturnValue(true),
    openChangeStream: vi.fn(),
    dropLocal: vi.fn().mockResolvedValue(undefined),
  };
}

/** Drain pending promise reactions without moving the fake clock. */
async function flush(rounds = 50): Promise<void> {
  for (let round = 0; round < rounds; round += 1) {
    await Promise.resolve();
  }
}

function installEnvironment(options: { pollInterval?: number } = {}) {
  const windowListeners = new Map<string, Array<() => void>>();
  const documentListeners = new Map<string, Array<() => void>>();
  const addListener = (listeners: Map<string, Array<() => void>>) => (type: string, listener: () => void) => {
    const list = listeners.get(type) ?? [];
    list.push(listener);
    listeners.set(type, list);
  };
  const documentStub = {
    addEventListener: vi.fn(addListener(documentListeners)),
    visibilityState: 'visible',
  };
  vi.stubGlobal('window', { addEventListener: vi.fn(addListener(windowListeners)) });
  vi.stubGlobal('document', documentStub);

  const data = fakeData();
  const subscriptions = new Subscriptions();
  const events = { emit: vi.fn() };
  const engine = new SyncEngine({
    data: data as never,
    subscriptions,
    events: events as never,
    pollInterval: options.pollInterval ?? 10_000,
  });

  function fire(type: string, target: 'window' | 'document' = 'window'): void {
    const listeners = target === 'window' ? windowListeners : documentListeners;
    for (const listener of listeners.get(type) ?? []) listener();
  }

  return { data, subscriptions, events, engine, documentStub, fire };
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('Subscriptions', () => {
  it('notifies each listener once and removes a sid when its listeners are gone', () => {
    const subscriptions = new Subscriptions();
    const listener = vi.fn();
    subscriptions.add('a', listener);
    subscriptions.add('a', listener);
    subscriptions.add('b', vi.fn());

    expect(subscriptions.has('a')).toBe(true);
    expect(subscriptions.has('missing')).toBe(false);
    expect(subscriptions.sids()).toEqual(['a', 'b']);
    expect(subscriptions.isEmpty()).toBe(false);

    subscriptions.dispatch('a', null);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener).toHaveBeenCalledWith(null);

    const offA = subscriptions.add('a', vi.fn());
    offA();
    const offDuplicate = subscriptions.add('c', listener);
    offDuplicate();
    offDuplicate();
    expect(subscriptions.has('c')).toBe(false);

    subscriptions.dispatch('missing', null);
    expect(() => subscriptions.dispatch('a', new Uint8Array([1]))).not.toThrow();
  });

  it('isolates a throwing listener so the remaining subscribers still run', () => {
    const subscriptions = new Subscriptions();
    const failure = new Error('listener failed');
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const after = vi.fn();
    subscriptions.add('a', () => {
      throw failure;
    });
    subscriptions.add('a', after);

    expect(() => subscriptions.dispatch('a', null)).not.toThrow();
    expect(after).toHaveBeenCalledWith(null);
    expect(consoleError).toHaveBeenCalledWith('[slotsyncjs] subscriber threw', failure);
    consoleError.mockRestore();
  });
});

describe('SyncEngine stream lifecycle', () => {
  it('starts a generation on subscribe and cancels the stream on the last unsubscribe', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);
    expect(env.data.refreshSlot).toHaveBeenCalledWith('doc', true);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    stream.send('event: ready\ndata: {}\n\n');
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    unsubscribe();
    await flush();
    expect(stream.state.cancelled).toBe(true);
  });

  it('shares one generation between listeners and only stops after both unsubscribe', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const first = vi.fn();
    const second = vi.fn();
    const unsubscribeFirst = env.engine.subscribe('doc', first);
    await flush();
    const unsubscribeSecond = env.engine.subscribe('doc', second);
    await flush();

    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    env.subscriptions.dispatch('doc', new Uint8Array([1]));
    expect(first).toHaveBeenCalledTimes(1);
    expect(second).toHaveBeenCalledTimes(1);

    unsubscribeFirst();
    env.subscriptions.dispatch('doc', null);
    expect(first).toHaveBeenCalledTimes(1);
    expect(second).toHaveBeenCalledTimes(2);
    expect(second).toHaveBeenLastCalledWith(null);
    await flush();
    expect(stream.state.cancelled).toBe(false);

    unsubscribeSecond();
    await flush();
    expect(stream.state.cancelled).toBe(true);
  });

  it('refreshes a newly subscribed sid without restarting the running stream', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribeA = env.engine.subscribe('a', () => {});
    await flush();
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);

    const unsubscribeB = env.engine.subscribe('b', () => {});
    await flush();

    expect(env.data.refreshSlot).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('b', true);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    expect(env.data.refreshSlot).toHaveBeenCalledWith('a', true);

    unsubscribeA();
    unsubscribeB();
  });

  it('swallows a transient failure while refreshing a newly subscribed sid', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribeA = env.engine.subscribe('a', () => {});
    await flush();
    env.data.refreshSlot.mockRejectedValueOnce(new NetworkError());
    const unsubscribeB = env.engine.subscribe('b', () => {});
    await flush();

    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('b', true);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    expect(stream.state.cancelled).toBe(false);

    unsubscribeA();
    unsubscribeB();
  });

  it('backs off exponentially across drops and resets the delay after a ready frame', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 10_000 });
    const streams = [controlledStream(), controlledStream(), controlledStream(), controlledStream()];
    for (const stream of streams) env.data.openChangeStream.mockResolvedValueOnce(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('doc', true);

    // First drop: failures = 1, delay = max(1000, 10_000 * 2) = 20_000.
    streams[0].close();
    await flush();
    await vi.advanceTimersByTimeAsync(19_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('doc', false);

    // Second drop without a ready frame: failures = 2, delay = 10_000 * 4 = 40_000.
    streams[1].close();
    await flush();
    await vi.advanceTimersByTimeAsync(39_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(3);

    // A ready frame clears the failure count, so the next drop waits 20_000 again.
    streams[2].send('event: ready\ndata: {}\n\n');
    await flush();
    streams[2].close();
    await flush();
    await vi.advanceTimersByTimeAsync(19_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(3);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(4);

    unsubscribe();
    await flush();
    expect(streams[3].state.cancelled).toBe(true);
  });

  it('enforces a minimum reconnect delay of one second', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 100 });
    const first = controlledStream();
    const second = controlledStream();
    env.data.openChangeStream.mockResolvedValueOnce(first.response).mockResolvedValueOnce(second.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    first.close();
    await flush();
    await vi.advanceTimersByTimeAsync(999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);

    unsubscribe();
  });

  it('caps the reconnect delay at five minutes', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 100_000 });
    const streams = [controlledStream(), controlledStream(), controlledStream()];
    for (const stream of streams) env.data.openChangeStream.mockResolvedValueOnce(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    streams[0].close();
    await flush();
    await vi.advanceTimersByTimeAsync(199_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);

    // 100_000 * 2^2 = 400_000 would exceed the five-minute ceiling.
    streams[1].close();
    await flush();
    await vi.advanceTimersByTimeAsync(299_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(3);

    unsubscribe();
  });

  it('schedules a reconnect when the change stream cannot be opened', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 10_000 });
    const stream = controlledStream();
    env.data.openChangeStream.mockRejectedValueOnce(new NetworkError()).mockResolvedValueOnce(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(19_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('doc', false);

    unsubscribe();
  });

  it('stops attempting to sync when the refresh reports a terminal error', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    env.data.refreshSlot.mockRejectedValueOnce(new CidDeletedError());

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.openChangeStream).not.toHaveBeenCalled();

    await vi.advanceTimersByTimeAsync(600_000);
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);
    expect(env.data.openChangeStream).not.toHaveBeenCalled();
    unsubscribe();
  });

  it.each([
    ['scope denied', () => new ScopeDeniedError()],
    ['unauthenticated', () => new SlotSyncError('auth expired', { code: 'auth_expired', status: 401 })],
  ])('stops attempting to sync on a %s refresh failure', async (_name, makeError) => {
    vi.useFakeTimers();
    const env = installEnvironment();
    env.data.refreshSlot.mockRejectedValueOnce(makeError());

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.openChangeStream).not.toHaveBeenCalled();

    await vi.advanceTimersByTimeAsync(600_000);
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);
    expect(env.data.openChangeStream).not.toHaveBeenCalled();
    unsubscribe();
  });

  it('still opens the stream after a transient refresh failure', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);
    env.data.refreshSlot.mockRejectedValueOnce(new NetworkError());

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    expect(stream.state.cancelled).toBe(false);
    unsubscribe();
  });

  it('clears an armed reconnect timer when the last subscriber leaves', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 10_000 });
    const first = controlledStream();
    const second = controlledStream();
    env.data.openChangeStream.mockResolvedValueOnce(first.response).mockResolvedValueOnce(second.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    first.close();
    await flush();

    unsubscribe();
    await flush();
    await vi.advanceTimersByTimeAsync(60_000);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);

    // Resubscribing starts a new generation whose first refresh suppresses deletions again.
    const resubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('doc', true);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);
    resubscribe();
  });
});

describe('SyncEngine change frames and browser events', () => {
  it('refreshes on a newer upsert and ignores stale, equal and unsubscribed frames', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    env.data.refreshSlot.mockClear();
    env.data.shouldRefresh.mockImplementation(
      (_sid, version) => compareVersions(version, { incarnation: 2, version: 5 }) > 0,
    );

    stream.send(upsertFrame('doc', 5, 2));
    // A lower incarnation is older even when its version number is much higher.
    stream.send(upsertFrame('doc', 999, 1));
    await flush();
    expect(env.data.shouldRefresh).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).not.toHaveBeenCalled();

    stream.send(upsertFrame('other', 99, 9));
    await flush();
    expect(env.data.shouldRefresh).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).not.toHaveBeenCalled();

    stream.send(upsertFrame('doc', 6, 2));
    await flush();
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(1);
    expect(env.data.refreshSlot).toHaveBeenCalledWith('doc');

    env.data.shouldRefresh.mockReturnValue(true);
    stream.send(upsertFrame('doc', 1));
    await flush();
    expect(env.data.refreshSlot).toHaveBeenCalledTimes(2);
    expect(env.data.refreshSlot).toHaveBeenLastCalledWith('doc');

    unsubscribe();
  });

  it('drops local state for subscribed slots on delete frames only', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    expect(env.data.dropLocal).not.toHaveBeenCalled();

    stream.send(deleteFrame('other'));
    await flush();
    expect(env.data.dropLocal).not.toHaveBeenCalled();

    stream.send(deleteFrame('doc'));
    await flush();
    expect(env.data.dropLocal).toHaveBeenCalledTimes(1);
    expect(env.data.dropLocal).toHaveBeenCalledWith('doc');

    unsubscribe();
  });

  it('stops and emits cid-deleted on a fatal stream frame', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();
    const stream = controlledStream();
    env.data.openChangeStream.mockResolvedValue(stream.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    stream.send('event: fatal\ndata: {"reason":"cid_deleted"}\n\n');
    await flush();

    expect(env.events.emit).toHaveBeenCalledWith('cid-deleted', expect.any(CidDeletedError));
    await flush();
    expect(stream.state.cancelled).toBe(true);

    await vi.advanceTimersByTimeAsync(600_000);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);
    unsubscribe();
  });

  it('emits online/offline events without starting an idle engine', async () => {
    vi.useFakeTimers();
    const env = installEnvironment();

    env.fire('offline');
    env.fire('online');
    expect(env.events.emit).toHaveBeenCalledWith('offline', undefined);
    expect(env.events.emit).toHaveBeenCalledWith('online', undefined);

    await vi.advanceTimersByTimeAsync(10_000);
    expect(env.data.refreshSlot).not.toHaveBeenCalled();
    expect(env.data.openChangeStream).not.toHaveBeenCalled();
  });

  it('reconnects immediately on online, replacing a pending backoff timer', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 10_000 });
    const first = controlledStream();
    const second = controlledStream();
    env.data.openChangeStream.mockResolvedValueOnce(first.response).mockResolvedValueOnce(second.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();
    first.close();
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    env.fire('online');
    expect(env.events.emit).toHaveBeenCalledWith('online', undefined);
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);

    // The old 20 second backoff was cleared, so no extra connection appears.
    await vi.advanceTimersByTimeAsync(20_000);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);

    unsubscribe();
  });

  it('reconnects on visibilitychange only while running and disconnected', async () => {
    vi.useFakeTimers();
    const env = installEnvironment({ pollInterval: 10_000 });
    const first = controlledStream();
    const second = controlledStream();
    env.data.openChangeStream.mockResolvedValueOnce(first.response).mockResolvedValueOnce(second.response);

    const unsubscribe = env.engine.subscribe('doc', () => {});
    await flush();

    // While the stream is open, becoming visible is a no-op.
    env.fire('visibilitychange', 'document');
    await vi.advanceTimersByTimeAsync(1);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    first.close();
    await flush();
    env.documentStub.visibilityState = 'hidden';
    env.fire('visibilitychange', 'document');
    await vi.advanceTimersByTimeAsync(19_999);
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(1);

    env.documentStub.visibilityState = 'visible';
    env.fire('visibilitychange', 'document');
    await vi.advanceTimersByTimeAsync(1);
    await flush();
    expect(env.data.openChangeStream).toHaveBeenCalledTimes(2);

    unsubscribe();
  });
});
