import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

/** In-memory Storage: default non-persistent mode (#33). */
export class MemoryStorage implements Storage {
  private readonly values = new Map<string, string>();

  get length(): number {
    return this.values.size;
  }

  clear(): void {
    this.values.clear();
  }

  getItem(key: string): string | null {
    return this.values.get(key) ?? null;
  }

  key(index: number): string | null {
    return [...this.values.keys()][index] ?? null;
  }

  removeItem(key: string): void {
    this.values.delete(key);
  }

  setItem(key: string, value: string): void {
    this.values.set(key, String(value));
  }
}

/**
 * Synchronous JSON-file Storage. OAuth registrations, tokens and PKCE state
 * live in state.json inside the caller supplied storage directory. Writes are
 * atomic (temp file + rename), so a crash cannot leave half a credential.
 */
export class FileStorage implements Storage {
  private readonly values = new Map<string, string>();
  private readonly file: string;

  constructor(directory: string) {
    mkdirSync(directory, { recursive: true, mode: 0o700 });
    this.file = join(directory, 'state.json');
    try {
      const parsed = JSON.parse(readFileSync(this.file, 'utf8')) as Record<string, unknown>;
      for (const [key, value] of Object.entries(parsed)) {
        if (typeof value === 'string') this.values.set(key, value);
      }
    } catch {
      // First run or an unreadable store: refill by re-authorizing.
    }
  }

  get length(): number {
    return this.values.size;
  }

  clear(): void {
    this.values.clear();
    this.persist();
  }

  getItem(key: string): string | null {
    return this.values.get(key) ?? null;
  }

  key(index: number): string | null {
    return [...this.values.keys()][index] ?? null;
  }

  removeItem(key: string): void {
    this.values.delete(key);
    this.persist();
  }

  setItem(key: string, value: string): void {
    this.values.set(key, String(value));
    this.persist();
  }

  private persist(): void {
    const temporary = `${this.file}.${process.pid}.tmp`;
    writeFileSync(temporary, JSON.stringify(Object.fromEntries(this.values)), { mode: 0o600 });
    renameSync(temporary, this.file);
  }
}
