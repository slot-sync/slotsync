import { SlotSyncError } from './errors.js';
import type { VersionRef } from './version.js';

/** Callbacks the sync engine wires into the stream. */
export interface ChangeStreamHandlers {
  onReady(): void;
  onUpsert(sid: string, version: VersionRef): void;
  onDelete(sid: string): void;
  onFatal(reason: string): void;
  /** Stream ended (server close, network drop, close(), or open failure). */
  onDisconnect(): void;
}

interface ChangeFrame {
  op?: unknown;
  sid?: unknown;
  version?: unknown;
  incarnation?: unknown;
}

/**
 * Change stream consumer (backend protocol §6). Unidirectional SSE, metadata only.
 *
 * Deliberately dumb: parse frames, hand them to the handlers, and end.
 * Reconnection, reconciliation and the self-write echo check live in the sync
 * engine, because they need the local cache.
 */
export class ChangeStream {
  private readonly open: () => Promise<Response>;
  private readonly handlers: ChangeStreamHandlers;
  private reader: ReadableStreamDefaultReader<Uint8Array> | null = null;
  private closed = false;

  constructor(open: () => Promise<Response>, handlers: ChangeStreamHandlers) {
    this.open = open;
    this.handlers = handlers;
  }

  /** Connect and consume until the stream ends or close() is called. */
  async connect(): Promise<void> {
    if (typeof ReadableStream === 'undefined' || typeof TextDecoder === 'undefined') {
      throw new SlotSyncError('This environment does not support streaming responses.', {
        code: 'unsupported_environment',
      });
    }

    try {
      const response = await this.open();
      if (!response.body) return;

      this.reader = response.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '';

      while (!this.closed) {
        const { done, value } = await this.reader.read();
        if (done) break;

        buffer += decoder.decode(value, { stream: true });
        let boundary = buffer.indexOf('\n\n');
        while (boundary >= 0) {
          this.dispatchFrame(buffer.slice(0, boundary));
          buffer = buffer.slice(boundary + 2);
          boundary = buffer.indexOf('\n\n');
        }
      }
    } catch {
      // Network drop or open failure: reconnection is the engine's job.
    } finally {
      this.reader = null;
      if (!this.closed) this.handlers.onDisconnect();
    }
  }

  /** Stop consuming; the owning engine then decides whether to reconnect. */
  close(): void {
    this.closed = true;
    void this.reader?.cancel().catch(() => undefined);
  }

  private dispatchFrame(frame: string): void {
    let event = 'message';
    let data = '';

    for (const line of frame.split('\n')) {
      if (line.startsWith('event:')) {
        event = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        data += line.slice(5).trim();
      }
    }

    if (event === 'ready') {
      this.handlers.onReady();
      return;
    }

    if (event === 'fatal') {
      this.handlers.onFatal(parseReason(data));
      return;
    }

    if (event !== 'change') return;

    let parsed: ChangeFrame;
    try {
      parsed = JSON.parse(data) as ChangeFrame;
    } catch {
      return; // Malformed frame: the next reconcile covers the gap.
    }

    if (typeof parsed.sid !== 'string') return;

    if (parsed.op === 'delete') {
      this.handlers.onDelete(parsed.sid);
    } else if (parsed.op === 'upsert' && typeof parsed.version === 'number') {
      this.handlers.onUpsert(parsed.sid, {
        version: parsed.version,
        incarnation: typeof parsed.incarnation === 'number' ? parsed.incarnation : 0,
      });
    }
  }
}

function parseReason(data: string): string {
  try {
    const parsed = JSON.parse(data) as { reason?: unknown };
    return typeof parsed.reason === 'string' ? parsed.reason : 'unknown';
  } catch {
    return 'unknown';
  }
}
