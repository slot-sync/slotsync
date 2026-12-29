import { CidDeletedError, RateLimitedError, ScopeDeniedError, SlotSyncError } from './errors.js';
import type { DataApi } from './data.js';
import type { EventBus } from './events.js';
import type { VersionRef } from './version.js';
import { ChangeStream } from './stream.js';

export type SlotSubscriber = (value: Uint8Array | null) => void;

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

  has(sid: string): boolean {
    return this.listeners.has(sid);
  }

  sids(): string[] {
    return [...this.listeners.keys()];
  }

  isEmpty(): boolean {
    return this.listeners.size === 0;
  }
}

interface SyncEngineOptions {
  data: DataApi;
  subscriptions: Subscriptions;
  events: EventBus;
  /** Clear cache, then report a deleted cid. Falls back to emitting directly. */
  onCidDeleted?: (error: CidDeletedError) => void | Promise<void>;
  /** Reconnect backoff base. The change stream replaces periodic polling. */
  pollInterval: number;
}

/**
 * Sync engine. Primary channel = the metadata change stream (protocol §6).
 *
 * Subscription freshness is owed only to the slots the application subscribed to:
 * on (re)connect we conditionally read those slots (`If-None-Match`), never walk
 * the whole slot list (issue #46). A dropped connection ends the subscription;
 * reconnecting starts a fresh one.
 */
export class SyncEngine {
  private readonly options: SyncEngineOptions;
  private stream: ChangeStream | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private stopped = true;
  private connecting = false;
  private failures = 0;
  /** Whether the current subscription generation has done its first per-slot refresh. */
  private synced = false;

  constructor(options: SyncEngineOptions) {
    this.options = options;

    // Browser-only throttling/online shaping is capability-gated (#33):
    // non-browser hosts keep the same subscription semantics without it.
    if (typeof window !== 'undefined' && typeof document !== 'undefined') {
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
  }

  /** Stop the stream and any pending reconnect; used on process exit (#33). */
  close(): void {
    this.stop();
  }

  subscribe(sid: string, listener: SlotSubscriber): () => void {
    const alreadySubscribed = this.options.subscriptions.has(sid);
    const remove = this.options.subscriptions.add(sid, listener);
    if (this.stopped) {
      this.start();
    } else if (!alreadySubscribed) {
      // New subscription on a running engine: resolve it with one conditional read.
      // A slot deleted before this subscription must not produce a deletion callback.
      void this.options.data.refreshSlot(sid, true).catch(() => {
        // Transient failure: the reconnect/refresh path covers it.
      });
    }

    return () => {
      remove();
      if (this.options.subscriptions.isEmpty()) this.stop();
    };
  }

  private start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.failures = 0;
    this.synced = false;
    void this.connect();
  }

  private stop(): void {
    this.stopped = true;
    this.synced = false;
    if (this.timer !== null) {
      clearTimeout(this.timer);
      this.timer = null;
    }
    this.stream?.close();
    this.stream = null;
  }

  /** Refresh every subscribed slot, then open the change stream (protocol §6.4). */
  private async connect(): Promise<void> {
    if (this.stopped || this.connecting || this.stream !== null) return;
    this.connecting = true;

    try {
      try {
        await this.refreshSubscribed(!this.synced);
        this.synced = true;
      } catch (error) {
        if (this.handleFatal(error)) return;
        // Transient failure on the per-slot refresh: still try to open the stream.
      }
      if (this.stopped) return;

      const stream = new ChangeStream(
        () => this.options.data.openChangeStream(),
        {
          onReady: () => {
            this.failures = 0;
          },
          onUpsert: (sid, version) => {
            if (!this.options.subscriptions.has(sid)) return;
            void this.onUpsert(sid, version);
          },
          onDelete: (sid) => {
            if (this.options.subscriptions.has(sid)) {
              void this.options.data.dropLocal(sid);
            }
          },
          onFatal: () => {
            this.stop();
            const error = new CidDeletedError('cid deleted');
            if (this.options.onCidDeleted) {
              void Promise.resolve(this.options.onCidDeleted(error)).catch(() => undefined);
            } else {
              this.options.events.emit('cid-deleted', error);
            }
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

  /** Skip frames whose version is not newer than what this instance delivered (§6.5). */
  private async onUpsert(sid: string, version: VersionRef): Promise<void> {
    if (!this.options.data.shouldRefresh(sid, version)) return;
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

  /**
   * Refresh exactly the subscribed slots, one conditional read each.
   *
   * @param suppressDeletedCallback first refresh of a subscription generation:
   *   slots already deleted when the subscription starts produce no callback.
   */
  private async refreshSubscribed(suppressDeletedCallback: boolean): Promise<void> {
    for (const sid of this.options.subscriptions.sids()) {
      try {
        await this.options.data.refreshSlot(sid, suppressDeletedCallback);
      } catch (error) {
        if (this.handleFatal(error)) return;
        // One slot's transient failure must not block the others.
      }
    }
  }
}
