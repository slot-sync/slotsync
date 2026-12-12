declare module 'zstd-codec' {
  export const ZstdCodec: {
    /** Emscripten entry point; the callback fires once the WASM runtime is ready. */
    run(callback: (zstd: unknown) => void): void;
  };
}
