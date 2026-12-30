/**
 * Environment services the auth flow needs (#33).
 *
 * The browser implementation is the default and keeps the historical
 * behaviour byte-for-byte. A non-browser host supplies its own storage,
 * callback URL handling and (optionally) an interactive loopback receiver.
 */
export interface AuthEnvironment {
  /**
   * Interactive hosts (CLI loopback) await the callback inside assign();
   * afterwards currentUrl() must expose the callback URL.
   */
  readonly interactive?: boolean;
  /** UA product token sent on OAuth/data requests; browsers must not set one. */
  readonly userAgent?: string;
  currentUrl(): string;
  origin(): string;
  assign(url: string): void | Promise<void>;
  replace(url: string): void;
  /** Remove OAuth callback parameters from the visible/current URL. */
  cleanUrl(pathAndQuery: string): void;
  localStorage(): Storage | null;
  sessionStorage(): Storage | null;
}

export class BrowserAuthEnvironment implements AuthEnvironment {
  currentUrl(): string {
    return window.location.href;
  }

  origin(): string {
    return window.location.origin;
  }

  assign(url: string): void {
    window.location.assign(url);
  }

  replace(url: string): void {
    window.location.replace(url);
  }

  cleanUrl(pathAndQuery: string): void {
    window.history.replaceState(window.history.state, '', pathAndQuery);
  }

  localStorage(): Storage | null {
    try {
      return window.localStorage;
    } catch {
      return null;
    }
  }

  sessionStorage(): Storage | null {
    try {
      return window.sessionStorage;
    } catch {
      return null;
    }
  }
}
