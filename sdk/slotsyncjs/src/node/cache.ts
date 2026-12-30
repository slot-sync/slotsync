import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  cacheEvictionVictims,
  resolveCacheLimits,
  type CacheLimits,
  type CachedSlot,
  type ValueCache,
} from '../cache.js';

interface StoredCache {
  entries: Array<Omit<CachedSlot, 'value' | 'checkpointValue'> & {
    value: string;
    checkpointValue?: string;
  }>;
}

function encodeEntry(entry: CachedSlot): StoredCache['entries'][number] {
  return {
    ...entry,
    value: Buffer.from(entry.value).toString('base64'),
    checkpointValue: entry.checkpointValue
      ? Buffer.from(entry.checkpointValue).toString('base64')
      : undefined,
  };
}

function decodeEntry(entry: StoredCache['entries'][number]): CachedSlot {
  return {
    ...entry,
    value: new Uint8Array(Buffer.from(entry.value, 'base64')),
    checkpointValue: entry.checkpointValue
      ? new Uint8Array(Buffer.from(entry.checkpointValue, 'base64'))
      : undefined,
  };
}

/** LRU value cache with the browser cache's eviction semantics. */
export class MemoryValueCache implements ValueCache {
  protected readonly entries = new Map<string, CachedSlot>();
  private readonly limits: CacheLimits;
  private clock = 0;

  constructor(options: { maxEntries?: number; maxBytes?: number } = {}) {
    this.limits = resolveCacheLimits(options);
  }

  async get(sid: string): Promise<CachedSlot | null> {
    const entry = this.entries.get(sid);
    if (!entry) return null;
    const touched = { ...entry, last_used_at: this.nextAccessTime() };
    this.entries.set(sid, touched);
    await this.persist();
    return touched;
  }

  async put(entry: CachedSlot): Promise<void> {
    this.entries.set(entry.sid, { ...entry, last_used_at: this.nextAccessTime() });
    for (const sid of cacheEvictionVictims([...this.entries.values()], this.limits)) {
      this.entries.delete(sid);
    }
    await this.persist();
  }

  async delete(sid: string): Promise<void> {
    this.entries.delete(sid);
    await this.persist();
  }

  async clear(): Promise<void> {
    this.entries.clear();
    await this.persist();
  }

  async all(): Promise<CachedSlot[]> {
    return [...this.entries.values()];
  }

  async clearScope(): Promise<void> {
    await this.clear();
  }

  /** Persistence hook; memory mode deliberately does nothing. */
  protected async persist(): Promise<void> {}

  private nextAccessTime(): number {
    this.clock = Math.max(this.clock + 1, Date.now() * 1000);
    return this.clock;
  }
}

/** File-backed cache; values live beside credentials in the same directory. */
export class FileValueCache extends MemoryValueCache {
  private readonly file: string;

  constructor(
    directory: string,
    options: { maxEntries?: number; maxBytes?: number } = {},
    scope = 'default',
  ) {
    super(options);
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    const partition = createHash('sha256').update(scope).digest('hex').slice(0, 16);
    this.file = join(directory, `cache-${partition}.json`);
    try {
      const stored = JSON.parse(readFileSync(this.file, 'utf8')) as StoredCache;
      for (const entry of stored.entries ?? []) this.entries.set(entry.sid, decodeEntry(entry));
    } catch {
      // Missing/corrupt cache: refill from the gateway, never fail startup.
    }
  }

  protected override async persist(): Promise<void> {
    const stored: StoredCache = { entries: [...this.entries.values()].map(encodeEntry) };
    const temporary = `${this.file}.${process.pid}.tmp`;
    writeFileSync(temporary, JSON.stringify(stored), { mode: 0o600 });
    renameSync(temporary, this.file);
  }
}
