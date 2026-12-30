import { afterEach, describe, expect, it, vi } from 'vitest';
import type { SlotCache } from '../src/cache.js';
import { DataApi } from '../src/data.js';
import type { SlotSyncError } from '../src/errors.js';
import type { HttpClient } from '../src/http.js';
import { createSlotSync, isSid, SID_MAX_LENGTH, SID_PATTERN } from '../src/index.js';
import { assertSid } from '../src/sid.js';

afterEach(() => vi.unstubAllGlobals());

function fakeHttp(): HttpClient {
  return {
    getSlot: vi.fn(),
    putSlot: vi.fn(),
    deleteSlot: vi.fn(),
    patchSlot: vi.fn(),
    checkpointSlot: vi.fn(),
    listSlots: vi.fn(),
  } as unknown as HttpClient;
}

describe('sid grammar', () => {
  it('accepts the documented ASCII set and length boundaries', () => {
    for (const valid of ['a', 'player.current', 'A_1-2', '.', 'a'.repeat(SID_MAX_LENGTH)]) {
      expect(isSid(valid)).toBe(true);
      expect(() => assertSid(valid)).not.toThrow();
    }
    expect(SID_PATTERN.test('a'.repeat(128))).toBe(true);
  });

  it.each(['', 'player/current', 'has space', 'tab\t', 'null\0', '%', '?', '#', 'é', 'a'.repeat(129)])(
    'rejects %j before any gateway call',
    (invalid) => {
      expect(isSid(invalid)).toBe(false);
      expect(() => assertSid(invalid)).toThrowError(
        expect.objectContaining({ code: 'invalid_sid' }) as SlotSyncError,
      );
    },
  );
});

describe('data API sid validation', () => {
  it('rejects every data entry point without reading cache, invoking callbacks, or fetching', async () => {
    const http = fakeHttp();
    const data = new DataApi(http, null as unknown as SlotCache, () => undefined);
    const merge = vi.fn(() => 'next');
    const predicate = vi.fn(() => true);
    const operations = [
      () => data.get('player/current'),
      () => data.getSWR('player/current'),
      () => data.put('player/current', 'value'),
      () => data.delete('player/current'),
      () => data.putConditional('player/current', merge),
      () => data.deleteConditional('player/current', predicate),
    ];
    for (const operation of operations) {
      await expect(operation()).rejects.toMatchObject({ code: 'invalid_sid' });
    }
    expect(merge).not.toHaveBeenCalled();
    expect(predicate).not.toHaveBeenCalled();
    for (const method of Object.values(http)) {
      if (typeof method === 'function') expect(method).not.toHaveBeenCalled();
    }
  });
});

describe('subscribe sid validation', () => {
  it('throws synchronously before opening a stream', () => {
    vi.stubGlobal('window', {
      location: { origin: 'https://app.test', href: 'https://app.test', assign: vi.fn(), replace: vi.fn() },
      history: { state: null, replaceState: vi.fn() },
      localStorage: { getItem: () => null, setItem: vi.fn(), removeItem: vi.fn() },
      sessionStorage: { getItem: () => null, setItem: vi.fn(), removeItem: vi.fn() },
      addEventListener: vi.fn(),
    });
    vi.stubGlobal('document', { addEventListener: vi.fn(), visibilityState: 'visible' });
    const sync = createSlotSync({
      gatewayUrl: 'https://api.test',
      redirectUri: 'https://app.test/cb',
      cid: 'cid',
      accessToken: 'token',
    });
    expect(() => sync.subscribe('player/current', () => undefined)).toThrowError(
      expect.objectContaining({ code: 'invalid_sid' }) as SlotSyncError,
    );
  });
});
