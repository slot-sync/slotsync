import { ZstdCodec } from 'zstd-codec';

import { SlotSyncError } from './errors.js';

interface ZstdDict {
  get(): unknown;
}

interface ZstdSimple {
  compressUsingDict(content: Uint8Array, dict: ZstdDict): Uint8Array | null;
  decompressUsingDict(compressed: Uint8Array, dict: ZstdDict): Uint8Array | null;
}

interface ZstdModule {
  Simple: new () => ZstdSimple;
  Dict: {
    Compression: new (dict: Uint8Array, level?: number) => ZstdDict;
    Decompression: new (dict: Uint8Array) => ZstdDict;
  };
}

let zstdPromise: Promise<ZstdModule> | null = null;

function loadZstd(): Promise<ZstdModule> {
  if (!zstdPromise) {
    zstdPromise = new Promise<ZstdModule>((resolve) => {
      ZstdCodec.run((zstd) => resolve(zstd as ZstdModule));
    });
  }
  return zstdPromise;
}

/**
 * Apply a `zstd-patch` response body to the client-side checkpoint
 * (backend protocol §... issue #18). The dictionary must be the exact
 * checkpoint bytes the patch was produced against.
 */
export async function decompressPatch(patch: Uint8Array, checkpoint: Uint8Array): Promise<Uint8Array> {
  const zstd = await loadZstd();
  const dict = new zstd.Dict.Decompression(checkpoint);
  const restored = new zstd.Simple().decompressUsingDict(patch, dict);
  if (!restored) {
    throw new SlotSyncError('Failed to apply the zstd patch.', { code: 'invalid_patch' });
  }
  return restored;
}
