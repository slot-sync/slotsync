import { afterEach, describe, expect, it, vi } from 'vitest';
import { EventBus } from '../src/events.js';
import { RateLimitedError } from '../src/errors.js';

afterEach(() => {
  vi.restoreAllMocks();
});

describe('EventBus', () => {
  it('delivers a payload to every listener registered for that event only', () => {
    const bus = new EventBus();
    const first = vi.fn();
    const second = vi.fn();
    const other = vi.fn();
    bus.on('online', first);
    bus.on('online', second);
    bus.on('offline', other);

    bus.emit('online', undefined);

    expect(first).toHaveBeenCalledOnce();
    expect(first).toHaveBeenCalledWith(undefined);
    expect(second).toHaveBeenCalledOnce();
    expect(other).not.toHaveBeenCalled();
  });

  it('passes the error payload through to the listener', () => {
    const bus = new EventBus();
    const listener = vi.fn();
    bus.on('scope-denied', listener);
    const error = new RateLimitedError(3);

    bus.emit('scope-denied', error as never);

    expect(listener).toHaveBeenCalledWith(error);
  });

  it('stops delivery after the returned unsubscribe function is called', () => {
    const bus = new EventBus();
    const keep = vi.fn();
    const remove = vi.fn();
    bus.on('online', keep);
    const unsubscribe = bus.on('online', remove);

    unsubscribe();
    unsubscribe();
    bus.emit('online', undefined);

    expect(remove).not.toHaveBeenCalled();
    expect(keep).toHaveBeenCalledOnce();
  });

  it('does not register the same listener twice for one event', () => {
    const bus = new EventBus();
    const listener = vi.fn();
    bus.on('online', listener);
    bus.on('online', listener);

    bus.emit('online', undefined);

    expect(listener).toHaveBeenCalledOnce();
  });

  it('keeps delivering to other listeners when one throws', () => {
    const bus = new EventBus();
    const errorSpy = vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const order: string[] = [];
    bus.on('online', () => {
      order.push('throws');
      throw new Error('listener failed');
    });
    bus.on('online', () => {
      order.push('after');
    });

    expect(() => bus.emit('online', undefined)).not.toThrow();

    expect(order).toEqual(['throws', 'after']);
    expect(errorSpy).toHaveBeenCalledOnce();
  });

  it('is a no-op when no listener is registered', () => {
    const bus = new EventBus();

    expect(() => bus.emit('cid-deleted', undefined as never)).not.toThrow();
  });
});
