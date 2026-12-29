import { arch, platform } from 'node:os';
import {
  createSlotSyncWithRuntime,
  type SlotSync,
  type SlotSyncOptions,
} from '../index.js';
import { SlotSyncError } from '../errors.js';
import { FileValueCache, MemoryValueCache } from './cache.js';
import { NodeAuthEnvironment } from './environment.js';
import { FileStorage, MemoryStorage } from './storage.js';

export interface NodeSlotSyncOptions extends Omit<SlotSyncOptions, 'gatewayUrl' | 'redirectUri'> {
  /** Absolute gateway origin (no browser origin to fall back to). */
  gatewayUrl: string;
  /**
   * Storage directory. Omit it for the default non-persistent mode; supply it
   * to keep credentials and cached values across process restarts. Sharing one
   * directory between processes is undefined behaviour.
   */
  storage?: string;
  /** Override the CLI UA product token (mainly for tests/embedding). */
  userAgent?: string;
  /** Custom browser opener; useful for headless hosts and tests. */
  openBrowser?: (url: string) => void | Promise<void>;
  callbackTimeoutMs?: number;
}

/** CLI/<version> (<platform>; <arch>) slotsyncjs/<version>. */
export function cliUserAgent(version = '1.0.0'): string {
  return `CLI/${version} (${platform()}; ${arch()}) slotsyncjs/${version}`;
}

/**
 * Create the full SlotSync capability set on Node.js (auth, get/put/delete,
 * list, subscribe, policy.get). Authorization uses a loopback receiver and a
 * dynamically registered public client (#32).
 */
export async function createNodeSlotSync(options: NodeSlotSyncOptions): Promise<SlotSync> {
  let gatewayUrl: string;
  try {
    gatewayUrl = new URL(options.gatewayUrl).origin;
  } catch {
    throw new SlotSyncError('gatewayUrl must be an absolute URL on Node.js.', {
      code: 'invalid_options',
    });
  }

  const userAgent = options.userAgent ?? cliUserAgent();
  const localStorage = options.storage ? new FileStorage(options.storage) : new MemoryStorage();
  const savedPort = Number(localStorage.getItem('slotsync.node.loopback-port'));
  const { environment, redirectUri } = await NodeAuthEnvironment.create(
    {
      preferredPort: Number.isInteger(savedPort) && savedPort > 0 ? savedPort : undefined,
      localStorage,
      // PKCE state is process-local by design: a callback completes in the
      // process that opened the loopback receiver.
      sessionStorage: new MemoryStorage(),
      userAgent,
      openBrowser: options.openBrowser,
      callbackTimeoutMs: options.callbackTimeoutMs,
    },
    gatewayUrl,
  );
  localStorage.setItem('slotsync.node.loopback-port', new URL(redirectUri).port);

  const client = createSlotSyncWithRuntime(
    { ...options, gatewayUrl, redirectUri },
    {
      origin: () => gatewayUrl,
      environment,
      userAgent,
      createCache: (scope) =>
        options.storage
          ? new FileValueCache(options.storage, options.cache, scope)
          : new MemoryValueCache(options.cache),
    },
  );

  const close = () => {
    client.close();
    environment.close();
    process.removeListener('exit', close);
  };
  // Best-effort synchronous release on normal exit; CLI signal handlers call
  // close() explicitly. The server treats an abrupt disconnect identically.
  process.once('exit', close);
  return { ...client, close };
}

export { FileValueCache, MemoryValueCache } from './cache.js';
export { FileStorage, MemoryStorage } from './storage.js';
export { NodeAuthEnvironment } from './environment.js';
export * from '../index.js';
