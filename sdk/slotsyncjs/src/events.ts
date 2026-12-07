import type { CidDeletedError, ScopeDeniedError, SlotSyncError } from './errors.js';

export interface SlotSyncEventMap {
  offline: undefined;
  online: undefined;
  'scope-denied': ScopeDeniedError;
  'cid-deleted': CidDeletedError;
  /** Refresh was rejected; tokens and the value cache have been cleared. */
  'auth-expired': SlotSyncError;
}

export type SlotSyncEventName = keyof SlotSyncEventMap;
export type SlotSyncListener<K extends SlotSyncEventName> = (
  payload: SlotSyncEventMap[K],
) => void;

export class EventBus {
  private readonly listeners = new Map<SlotSyncEventName, Set<(payload: unknown) => void>>();

  on<K extends SlotSyncEventName>(event: K, listener: SlotSyncListener<K>): () => void {
    let set = this.listeners.get(event);
    if (!set) {
      set = new Set();
      this.listeners.set(event, set);
    }

    const wrapped = listener as (payload: unknown) => void;
    set.add(wrapped);

    return () => {
      set?.delete(wrapped);
      if (set?.size === 0) this.listeners.delete(event);
    };
  }

  emit<K extends SlotSyncEventName>(event: K, payload: SlotSyncEventMap[K]): void {
    const set = this.listeners.get(event);
    if (!set) return;

    for (const listener of [...set]) {
      try {
        listener(payload);
      } catch (error) {
        console.error(`[slotsyncjs] listener for "${event}" threw`, error);
      }
    }
  }
}
