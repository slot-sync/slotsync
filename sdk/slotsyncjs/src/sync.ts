import { CidDeletedError, RateLimitedError, ScopeDeniedError, SlotSyncError } from './errors.js';
import type { DataApi } from './data.js';
import type { EventBus } from './events.js';
import type { SlotMeta } from './types.js';
import { compareVersions, versionEquals, type VersionRef } from './version.js';
import { ChangeStream } from './stream.js';

export type SlotSubscriber = (value: Uint8Array | null) => void;

const PAGE_SIZE = 200;
const MAX_PAGES_PER_ROUND = 10_000;
const MAX_BACKOFF_MS = 5 * 60_000;

export class Subscriptions {
  private readonly listeners = new Map<string, Set<SlotSubscriber>>();

  add(sid: string, listener: SlotSubscriber): () => void {
    let set = this.listeners.get(sid);
    if (!set) {
      set = new Set();
      this.listeners.set(sid, set);
    }
    set.add(listener);

    return () => {
      set?.delete(listener);
      if (set?.size === 0) this.listeners.delete(sid);
    };
  }

  dispatch(sid: string, value: Uint8Array | null): void {
    const set = this.listeners.get(sid);
    if (!set) return;

    for (const listener of [...set]) {
      try {
        listener(value);
      } catch (error) {
        console.error('[slotsyncjs] subscriber threw', error);
      }
    }
  }

  isEmpty(): boolean {
    return this.listeners.size === 0;
  }
}

interface SyncEngineOptions {
  data: DataApi;
  subscriptions: Subscriptions;
  events: EventBus;
  /** Reconnect backoff base. The change stream replaces periodic polling. */
  pollInterval: number;
}

/**
 * Sync engine. Primary channel = the metadata change stream (protocol §6);
 * the list reconciliation runs on connect/reconnect to close any gap
 * (frames are best-effort and may be lost while disconnected).
 */
export class SyncEngine {
  private readonly options: SyncEngineOptions;
  private stream: ChangeStream | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private stopped = true;
  private connecting = false;
  private failures = 0;

  constructor(options: SyncEngineOptions) {
    this.options = options;

    window.addEventListener('online', () => {
      this.options.events.emit('online', undefined);
      if (!this.stopped) this.scheduleReconnect(0);
    });

    window.addEventListener('offline', () => {
      this.options.events.emit('offline', undefined);
    });

    document.addEventListener('visibilitychange', () => {
      if (this.stopped) return;
      if (document.visibilityState === 'visible' && this.stream === null) {
        this.scheduleReconnect(0);
      }
    });
  }

  subscribe(sid: string, listener: SlotSubscriber): () => void {
    const remove = this.options.subscriptions.add(sid, listener);
    if (this.stopped) this.start();

    return () => {
      remove();
      if (this.options.subscriptions.isEmpty()) this.stop();
    };
  }

  private start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.failures = 0;
    void this.connect();
  }

  private stop(): void {
    this.stopped = true;
    if (this.timer !== null) {
      clearTimeout(this.timer);
      this.timer = null;
    }
    this.stream?.close();
    this.stream = null;
  }

  /** One list reconciliation, then open the change stream (protocol §6.4). */
  private async connect(): Promise<void> {
    if (this.stopped || this.connecting || this.stream !== null) return;
    this.connecting = true;

    try {
      try {
        await this.round();
      } catch (error) {
        if (this.handleFatal(error)) return;
        // Transient failure on reconciliation: still try to open the stream.
      }
      if (this.stopped) return;

      const stream = new ChangeStream(
        () => this.options.data.openChangeStream(),
        {
          onReady: () => {
            this.failures = 0;
          },
          onUpsert: (sid, version) => {
            void this.onUpsert(sid, version);
          },
          onDelete: (sid) => {
            void this.options.data.dropLocal(sid);
          },
          onFatal: () => {
            this.options.events.emit('cid-deleted', new CidDeletedError('cid deleted'));
            this.stop();
          },
          onDisconnect: () => {
            this.onDisconnect();
          },
        },
      );
      this.stream = stream;
      await stream.connect();
    } finally {
      this.connecting = false;
    }
  }

  /** Skip frames whose version is not newer than the local cache (§6.5). */
  private async onUpsert(sid: string, version: VersionRef): Promise<void> {
    const local = await this.options.data.cachedVersion(sid);
    if (local !== null && compareVersions(version, local) <= 0) {
      return;
    }
    await this.options.data.refreshSlot(sid);
  }

  private onDisconnect(): void {
    if (this.stopped) return;
    this.stream = null;
    this.failures += 1;
    const exponential = Math.min(this.options.pollInterval * 2 ** this.failures, MAX_BACKOFF_MS);
    this.scheduleReconnect(Math.max(1000, exponential));
  }

  private scheduleReconnect(delayMs: number): void {
    if (this.stopped) return;
    if (this.timer !== null) clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.timer = null;
      void this.connect();
    }, Math.max(0, delayMs));
  }

  /** Return true when the error is terminal or already scheduled a retry. */
  private handleFatal(error: unknown): boolean {
    if (error instanceof CidDeletedError || error instanceof ScopeDeniedError) {
      this.stop();
      return true;
    }
    if (error instanceof SlotSyncError && error.status === 401) {
      this.stop();
      return true;
    }
    if (error instanceof RateLimitedError) {
      this.failures += 1;
      const retryAfterMs = error.retryAfter > 0 ? error.retryAfter * 1000 : 0;
      const exponential = Math.min(this.options.pollInterval * 2 ** this.failures, MAX_BACKOFF_MS);
      this.scheduleReconnect(Math.max(1000, retryAfterMs || exponential));
      return true;
    }
    return false;
  }

  /** Full metadata reconciliation: refresh changed slots, drop vanished ones. */
  private async round(): Promise<void> {
    const remote = new Map<string, SlotMeta>();
    let start = 0;
    let total = 0;

    for (let page = 0; page < MAX_PAGES_PER_ROUND; page += 1) {
      const result = await this.options.data.list({ start, end: start + PAGE_SIZE });
      total = result.total;

      for (const slot of result.slots) {
        remote.set(slot.sid, slot);
      }

      if (result.slots.length === 0) break;
      start += result.slots.length;
      if (start >= total) break;
    }

    const localList = await this.options.data.localSlots();
    const local = new Map(localList.map((slot) => [slot.sid, slot]));

    for (const meta of remote.values()) {
      const cached = local.get(meta.sid);
      const metaVersion: VersionRef = { incarnation: meta.incarnation, version: meta.version };
      if (!cached || !versionEquals(cached.version, metaVersion)) {
        await this.options.data.refreshSlot(meta.sid);
      }
    }

    for (const cached of localList) {
      if (!remote.has(cached.sid)) {
        await this.options.data.dropLocal(cached.sid);
      }
    }
  }
}
