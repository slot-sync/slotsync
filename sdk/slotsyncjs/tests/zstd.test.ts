import { describe, expect, it } from 'vitest';

import { decompressPatch } from '../src/zstd.js';

interface ZstdDict {
  get(): unknown;
}

interface ZstdSimple {
  compressUsingDict(content: Uint8Array, dict: ZstdDict): Uint8Array | null;
}

interface ZstdModule {
  Simple: new () => ZstdSimple;
  Dict: {
    Compression: new (dict: Uint8Array, level?: number) => ZstdDict;
  };
}

async function buildPatch(dict: Uint8Array, next: Uint8Array): Promise<Uint8Array> {
  const mod = (await import('zstd-codec')) as {
    ZstdCodec?: { run(callback: (zstd: unknown) => void): void };
    default?: { ZstdCodec?: { run(callback: (zstd: unknown) => void): void } };
  };
  const codec = mod.ZstdCodec ?? mod.default?.ZstdCodec;
  if (!codec) throw new Error('zstd-codec not available');

  const zstd = await new Promise<ZstdModule>((resolve) => {
    codec.run((value) => resolve(value as ZstdModule));
  });
  const dictRef = new zstd.Dict.Compression(dict, 3);
  const patch = new zstd.Simple().compressUsingDict(next, dictRef);
  if (!patch) throw new Error('failed to build the patch');
  return patch;
}

describe('decompressPatch', () => {
  it('applies a zstd delta against the exact checkpoint bytes', async () => {
    const dict = new Uint8Array(1_000).fill(65);
    const next = new Uint8Array(1_000).fill(65);
    next[999] = 66;

    const patch = await buildPatch(dict, next);
    expect(patch.byteLength).toBeLessThan(next.byteLength);

    const restored = await decompressPatch(patch, dict);
    expect(restored.byteLength).toBe(next.byteLength);
    expect(restored[999]).toBe(66);
  });
});
