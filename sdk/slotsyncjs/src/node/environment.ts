import { spawn } from 'node:child_process';
import { createServer, type Server } from 'node:http';
import { SlotSyncError } from '../errors.js';
import type { AuthEnvironment } from '../auth-environment.js';

export interface NodeAuthEnvironmentOptions {
  localStorage: Storage;
  sessionStorage: Storage;
  userAgent: string;
  /** Open the system browser; tests may perform the redirect themselves. */
  openBrowser?: (url: string) => void | Promise<void>;
  callbackTimeoutMs?: number;
  /** Reuse the persisted loopback identity across process restarts. */
  preferredPort?: number;
}

export function openSystemBrowser(url: string): void {
  const command =
    process.platform === 'darwin' ? 'open' : process.platform === 'win32' ? 'cmd' : 'xdg-open';
  const args = process.platform === 'win32' ? ['/c', 'start', '', url] : [url];
  try {
    spawn(command, args, { detached: true, stdio: 'ignore' }).unref();
  } catch {
    // Headless hosts: the CLI always prints the authorization URL as well.
  }
}

/**
 * Loopback OAuth receiver (RFC 8252): the CLI itself receives the callback on
 * 127.0.0.1, so no application-served browser page is involved.
 */
export class NodeAuthEnvironment implements AuthEnvironment {
  readonly interactive = true;
  readonly userAgent: string;

  private readonly options: NodeAuthEnvironmentOptions;
  private readonly server: Server;
  private readonly stores: { local: Storage; session: Storage };
  private port = 0;
  private url: string;
  private pending:
    | { resolve: (url: string) => void; reject: (error: Error) => void; timer: NodeJS.Timeout }
    | undefined;

  private constructor(options: NodeAuthEnvironmentOptions, gatewayOrigin: string) {
    this.options = options;
    this.userAgent = options.userAgent;
    this.stores = { local: options.localStorage, session: options.sessionStorage };
    this.url = gatewayOrigin;
    this.server = createServer((request, response) => {
      const callback = `http://127.0.0.1:${this.port}${request.url ?? '/'}`;
      response.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      response.end(
        '<!doctype html><meta charset="utf-8"><title>SlotSync</title><p>Authorization complete. You can return to the CLI.</p>',
      );
      const pending = this.pending;
      if (pending) {
        clearTimeout(pending.timer);
        this.pending = undefined;
        pending.resolve(callback);
      }
    });
  }

  static async create(
    options: NodeAuthEnvironmentOptions,
    gatewayOrigin: string,
  ): Promise<{ environment: NodeAuthEnvironment; redirectUri: string }> {
    const environment = new NodeAuthEnvironment(options, gatewayOrigin);
    await new Promise<void>((resolve, reject) => {
      environment.server.once('error', reject);
      environment.server.listen(options.preferredPort ?? 0, '127.0.0.1', () => resolve());
    });
    const address = environment.server.address();
    if (!address || typeof address === 'string') {
      throw new SlotSyncError('Could not start the loopback OAuth receiver.', {
        code: 'unsupported_environment',
      });
    }
    environment.port = address.port;
    // The receiver stays alive for the process lifetime, but does not by
    // itself keep a CLI process running after other work is done.
    environment.server.unref();
    return {
      environment,
      redirectUri: `http://127.0.0.1:${environment.port}/callback`,
    };
  }

  currentUrl(): string {
    return this.url;
  }

  origin(): string {
    return new URL(this.url).origin;
  }

  async assign(authorizeUrl: string): Promise<void> {
    if (this.pending) throw new SlotSyncError('An authorization attempt is already pending.');
    const callback = new Promise<string>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending = undefined;
        reject(
          new SlotSyncError('Timed out waiting for the loopback OAuth callback.', {
            code: 'expired_state',
          }),
        );
      }, this.options.callbackTimeoutMs ?? 5 * 60_000);
      timer.unref();
      this.pending = { resolve, reject, timer };
    });

    try {
      await (this.options.openBrowser ?? openSystemBrowser)(authorizeUrl);
      this.url = await callback;
    } catch (error) {
      const pending = this.pending as { timer: NodeJS.Timeout } | undefined;
      if (pending) {
        clearTimeout(pending.timer);
        this.pending = undefined;
      }
      throw error;
    }
  }

  replace(url: string): void {
    this.url = url;
  }

  cleanUrl(pathAndQuery: string): void {
    this.url = new URL(pathAndQuery, this.url).toString();
  }

  localStorage(): Storage {
    return this.stores.local;
  }

  sessionStorage(): Storage {
    return this.stores.session;
  }

  close(): void {
    if (this.pending) {
      clearTimeout(this.pending.timer);
      this.pending.reject(new SlotSyncError('Authorization cancelled.'));
      this.pending = undefined;
    }
    this.server.close();
  }
}
