import { NetworkError, SlotSyncError } from './errors.js';
import { BrowserAuthEnvironment, type AuthEnvironment } from './auth-environment.js';
import type { ValueCache } from './cache.js';
import type { EventBus } from './events.js';
import type { Policy } from './types.js';
import { encodePolicy } from './policy-url.js';
import {
  clientScopeTemplate,
  registerClient,
  type ClientRegistration,
} from './registration.js';
import { clientStorageScope } from './scope.js';

export type AuthStatus = 'authenticated' | 'expired' | 'anonymous';

export interface InjectedTokens {
  accessToken: string;
  refreshToken?: string;
  expiresAt?: number;
}

export interface AuthOptions {
  baseUrl: string;
  /** Optional pre-registered client_id; omitted triggers RFC 7591 registration. */
  clientId?: string;
  redirectUri: string;
  cid: string;
  policy: Policy;
  cache: ValueCache;
  events: EventBus;
  injected?: InjectedTokens;
  /** Non-browser host services; defaults to the browser environment (#33). */
  environment?: AuthEnvironment;
}

interface StoredTokens {
  accessToken: string;
  refreshToken?: string;
  expiresAt?: number;
  scope?: string;
}

interface PkceEntry {
  verifier: string;
  state: string;
  redirectUri: string;
  returnTo: string;
  createdAt: number;
}

interface TokenResponse {
  access_token?: unknown;
  refresh_token?: unknown;
  expires_in?: unknown;
  scope?: unknown;
}

const ACCESS_EXPIRY_SKEW_MS = 60_000;
const PKCE_TTL_MS = 15 * 60_000;

/**
 * A refresh endpoint 4xx (other than timeout/rate limiting) definitively
 * rejects the refresh grant. Network errors and 429/5xx say nothing about
 * whether the stored grant is still valid, so they must leave credentials and
 * cached reads untouched.
 */
function isRefreshRejected(status: number): boolean {
  return status >= 400 && status < 500 && status !== 408 && status !== 429;
}

function bytesToBase64Url(bytes: Uint8Array): string {
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function randomToken(byteLength = 32): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  return bytesToBase64Url(bytes);
}

async function codeChallenge(verifier: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
  return bytesToBase64Url(new Uint8Array(digest));
}

export class AuthManager {
  readonly ready: Promise<void>;

  private readonly options: AuthOptions;
  private readonly injected: boolean;
  private readonly environment: AuthEnvironment;
  private readonly tokenKey: string;
  private readonly pkceKey: string;
  private readonly registrationKey: string;
  private tokens: StoredTokens | null;
  private refreshPromise: Promise<boolean> | null = null;
  private registerPromise: Promise<string> | null = null;
  private callbackError: unknown = null;

  constructor(options: AuthOptions) {
    this.options = options;
    this.injected = options.injected !== undefined;
    this.environment = options.environment ?? new BrowserAuthEnvironment();
    const scope = clientStorageScope(options);
    this.tokenKey = `slotsync.token.${scope}`;
    this.pkceKey = `slotsync.pkce.${scope}`;
    this.registrationKey = `slotsync.registration.${scope}`;
    this.tokens = this.injected
      ? {
          accessToken: options.injected?.accessToken ?? '',
          refreshToken: options.injected?.refreshToken,
          expiresAt: options.injected?.expiresAt,
        }
      : this.readStoredTokens();

    this.ready = this.injected
      ? Promise.resolve()
      : this.handleCallback().catch((error) => {
          this.callbackError = error;
          throw error;
        });
    // A callback failure must still be observable through login(); this only
    // prevents an unhandled rejection when the application never awaits it.
    void this.ready.catch(() => {});
  }

  get status(): AuthStatus {
    if (this.injected) {
      if (!this.tokens?.accessToken) return 'anonymous';
      return this.isAccessExpired() ? 'expired' : 'authenticated';
    }

    if (!this.tokens) return 'anonymous';
    if (this.tokens.accessToken && !this.isAccessExpired()) return 'authenticated';
    return this.tokens.refreshToken ? 'expired' : 'anonymous';
  }

  async login(): Promise<void> {
    if (this.injected) {
      throw new SlotSyncError('login() is unavailable when tokens are injected.', {
        code: 'injected_tokens',
      });
    }

    // Surface a failed callback once instead of silently starting a new
    // redirect (which would loop when the user denies authorization).
    if (this.callbackError) {
      const error = this.callbackError;
      this.callbackError = null;
      throw error;
    }

    const currentUrl = new URL(this.environment.currentUrl());
    if (
      this.isCallbackUrl(currentUrl) &&
      (currentUrl.searchParams.has('code') || currentUrl.searchParams.has('error'))
    ) {
      await this.ready;
      return;
    }

    if (this.tokens?.accessToken && !this.isAccessExpired()) return;

    if (this.tokens?.refreshToken) {
      const refreshed = await this.refreshAccessToken();
      if (refreshed) return;
    }

    const clientId = await this.ensureClientId();
    const verifier = randomToken(32);
    const state = randomToken(32);
    const entry: PkceEntry = {
      verifier,
      state,
      redirectUri: this.options.redirectUri,
      returnTo: this.environment.currentUrl(),
      createdAt: Date.now(),
    };
    this.writePkce(entry);

    const authorizeUrl = new URL('/oauth2/authorize', this.options.baseUrl);
    authorizeUrl.searchParams.set('response_type', 'code');
    authorizeUrl.searchParams.set('client_id', clientId);
    authorizeUrl.searchParams.set('redirect_uri', this.options.redirectUri);
    authorizeUrl.searchParams.set('code_challenge', await codeChallenge(verifier));
    authorizeUrl.searchParams.set('code_challenge_method', 'S256');
    authorizeUrl.searchParams.set('state', state);
    authorizeUrl.searchParams.set(
      'scope',
      `client:${this.options.cid}:read client:${this.options.cid}:write`,
    );
    authorizeUrl.searchParams.set('policy', encodePolicy(this.options.policy));

    await this.environment.assign(authorizeUrl.toString());
    if (this.environment.interactive) {
      // Loopback hosts received the callback inside assign().
      await this.handleCallback();
    }
    await this.ready;
  }

  async logout(): Promise<void> {
    if (this.injected) {
      throw new SlotSyncError('logout() is unavailable when tokens are injected.', {
        code: 'injected_tokens',
      });
    }

    const tokens = this.tokens;
    this.tokens = null;
    this.removeStoredTokens();
    this.removePkce();

    await this.clearCache();

    if (tokens) {
      await Promise.allSettled([
        this.revoke(tokens.accessToken, 'access_token'),
        ...(tokens.refreshToken
          ? [this.revoke(tokens.refreshToken, 'refresh_token')]
          : []),
      ]);
    }
  }

  /** Refresh proactively when the access token is (about to be) expired. */
  async getAccessToken(): Promise<string | null> {
    if (!this.tokens) return null;

    if (!this.injected && this.tokens.refreshToken && this.isAccessExpired()) {
      const refreshed = await this.refreshAccessToken();
      if (!refreshed) return null;
    }

    return this.tokens?.accessToken ?? null;
  }

  async refreshAccessToken(): Promise<boolean> {
    if (this.injected) return false;
    if (this.refreshPromise) return this.refreshPromise;

    const refreshToken = this.tokens?.refreshToken;
    if (!refreshToken) return false;

    const clientId = this.storedClientId();
    if (!clientId) {
      await this.failAuth('OAuth client registration is missing. Sign in again.');
      return false;
    }

    this.refreshPromise = (async () => {
      const response = await this.postToken({
        grant_type: 'refresh_token',
        refresh_token: refreshToken,
        client_id: clientId,
      });

      if (!response.ok) {
        const error = await this.readOAuthError(response);
        if (!isRefreshRejected(response.status)) throw error;
        await this.failAuth(error.message);
        return false;
      }

      const next = await this.parseTokenResponse(response);
      this.tokens = {
        ...next,
        refreshToken: next.refreshToken ?? refreshToken,
      };
      this.saveStoredTokens(this.tokens);
      return true;
    })().finally(() => {
      this.refreshPromise = null;
    });

    return this.refreshPromise;
  }

  private async handleCallback(): Promise<void> {
    const url = new URL(this.environment.currentUrl());
    if (!this.isCallbackUrl(url)) return;

    const oauthError = url.searchParams.get('error');
    if (oauthError) {
      const description = url.searchParams.get('error_description') ?? oauthError;
      this.clearCallbackParams();
      throw new SlotSyncError(description, { code: oauthError, status: 400 });
    }

    const code = url.searchParams.get('code');
    const state = url.searchParams.get('state');
    if (!code || !state) return;

    const entry = this.readPkce();
    if (!entry) {
      this.clearCallbackParams();
      throw new SlotSyncError('No PKCE state found for this callback.', { code: 'invalid_state' });
    }
    if (Date.now() - entry.createdAt > PKCE_TTL_MS) {
      this.removePkce();
      this.clearCallbackParams();
      throw new SlotSyncError('The PKCE authorization attempt has expired. Try again.', {
        code: 'expired_state',
      });
    }
    if (entry.state !== state) {
      this.removePkce();
      this.clearCallbackParams();
      throw new SlotSyncError('OAuth state does not match the pending authorization.', {
        code: 'invalid_state',
      });
    }

    const clientId = this.storedClientId();
    if (!clientId) {
      this.removePkce();
      this.clearCallbackParams();
      throw new SlotSyncError(
        'No stored dynamic client registration for this callback. Call auth.login() again to register and sign in.',
        { code: 'registration_missing' },
      );
    }

    let response: Response;
    try {
      response = await this.postToken({
        grant_type: 'authorization_code',
        code,
        redirect_uri: this.options.redirectUri,
        client_id: clientId,
        code_verifier: entry.verifier,
      });
    } catch (error) {
      this.clearCallbackParams();
      throw error;
    }

    if (!response.ok) {
      const error = await this.readOAuthError(response);
      this.removePkce();
      this.clearCallbackParams();
      throw error;
    }

    let tokens: StoredTokens;
    try {
      tokens = await this.parseTokenResponse(response);
    } catch (error) {
      this.removePkce();
      this.clearCallbackParams();
      throw error;
    }

    this.tokens = tokens;
    this.saveStoredTokens(tokens);
    this.removePkce();
    this.clearCallbackParams();

    this.restoreReturnTo(entry.returnTo);
  }

  private restoreReturnTo(returnTo: string): void {
    const target = new URL(returnTo);
    const current = new URL(this.environment.currentUrl());

    if (
      target.origin === current.origin &&
      target.pathname === current.pathname &&
      target.search === current.search
    ) {
      if (target.hash && target.hash !== current.hash) {
        this.environment.cleanUrl(target.pathname + target.search + target.hash);
      }
      return;
    }

    this.environment.replace(returnTo);
  }

  private isCallbackUrl(url: URL): boolean {
    const target = new URL(this.options.redirectUri, this.environment.origin());
    return url.origin === target.origin && url.pathname === target.pathname;
  }

  private clearCallbackParams(): void {
    const url = new URL(this.environment.currentUrl());
    for (const key of ['code', 'state', 'error', 'error_description', 'error_uri', 'scope']) {
      url.searchParams.delete(key);
    }
    this.environment.cleanUrl(url.pathname + url.search + url.hash);
  }

  private async failAuth(message: string): Promise<void> {
    if (this.injected) return;

    this.tokens = null;
    this.removeStoredTokens();

    await this.clearCache();

    this.options.events.emit(
      'auth-expired',
      new SlotSyncError(message, { code: 'auth_expired', status: 401 }),
    );
  }

  private async clearCache(): Promise<void> {
    try {
      const cache = this.options.cache as ValueCache & { clearScope?: () => Promise<void> };
      if (typeof cache.clearScope === 'function') {
        await cache.clearScope();
      } else {
        await cache.clear();
      }
    } catch {
      // Cache invalidation is best-effort; credentials are already handled.
    }
  }

  private isAccessExpired(): boolean {
    const expiresAt = this.tokens?.expiresAt;
    return expiresAt !== undefined && Date.now() >= expiresAt - ACCESS_EXPIRY_SKEW_MS;
  }

  private async postToken(params: Record<string, string>): Promise<Response> {
    try {
      return await fetch(new URL('/oauth2/token', this.options.baseUrl).toString(), {
        method: 'POST',
        headers: {
          'Content-Type': 'application/x-www-form-urlencoded',
          Accept: 'application/json',
          ...(this.environment.userAgent ? { 'User-Agent': this.environment.userAgent } : {}),
        },
        body: new URLSearchParams(params),
        cache: 'no-store',
      });
    } catch (cause) {
      throw new NetworkError('OAuth token request failed.', { cause });
    }
  }

  private async readOAuthError(response: Response): Promise<SlotSyncError> {
    let code = 'oauth_error';
    let description = response.statusText || 'OAuth request failed';
    try {
      const body = (await response.json()) as { error?: unknown; error_description?: unknown };
      if (typeof body.error === 'string') code = body.error;
      if (typeof body.error_description === 'string') description = body.error_description;
    } catch {
      // Keep the HTTP status text.
    }
    return new SlotSyncError(description, { code, status: response.status });
  }

  private async parseTokenResponse(response: Response): Promise<StoredTokens> {
    const body = (await response.json()) as TokenResponse;
    if (typeof body.access_token !== 'string' || body.access_token.length === 0) {
      throw new SlotSyncError('Token endpoint returned no access_token.', {
        code: 'invalid_response',
      });
    }

    const expiresIn = Number(body.expires_in);
    return {
      accessToken: body.access_token,
      refreshToken: typeof body.refresh_token === 'string' ? body.refresh_token : undefined,
      expiresAt: Number.isFinite(expiresIn) && expiresIn > 0 ? Date.now() + expiresIn * 1000 : undefined,
      scope: typeof body.scope === 'string' ? body.scope : undefined,
    };
  }

  private async revoke(token: string, hint: 'access_token' | 'refresh_token'): Promise<void> {
    try {
      await fetch(new URL('/oauth2/revoke', this.options.baseUrl).toString(), {
        method: 'POST',
        headers: {
          'Content-Type': 'application/x-www-form-urlencoded',
          Accept: 'application/json',
          ...(this.environment.userAgent ? { 'User-Agent': this.environment.userAgent } : {}),
        },
        body: new URLSearchParams({ token, token_type_hint: hint }),
        cache: 'no-store',
      });
    } catch {
      // logout() is local-first; a failed revoke must not resurrect the session.
    }
  }

  /** Explicit client_id, or the persisted dynamic registration's id. */
  private storedClientId(): string | null {
    if (this.options.clientId !== undefined) return this.options.clientId;
    return this.readStoredRegistration()?.clientId ?? null;
  }

  /**
   * Resolve a client_id for a new authorize request, registering once via
   * RFC 7591 when none is configured or persisted. Concurrent callers share
   * the same in-flight registration request.
   */
  private async ensureClientId(): Promise<string> {
    if (this.options.clientId !== undefined) return this.options.clientId;
    const stored = this.readStoredRegistration();
    if (stored) return stored.clientId;
    if (this.registerPromise) return this.registerPromise;

    this.registerPromise = (async () => {
      const registration = await registerClient({
        baseUrl: this.options.baseUrl,
        redirectUri: this.options.redirectUri,
        cid: this.options.cid,
        userAgent: this.environment.userAgent,
      });
      this.saveRegistration(registration);
      return registration.clientId;
    })().finally(() => {
      this.registerPromise = null;
    });

    return this.registerPromise;
  }

  private readStoredRegistration(): ClientRegistration | null {
    const raw = this.localStore?.getItem(this.registrationKey);
    if (!raw) return null;

    try {
      const parsed = JSON.parse(raw) as Partial<ClientRegistration>;
      if (typeof parsed.clientId !== 'string' || parsed.clientId.length === 0) return null;
      if (parsed.redirectUri !== this.options.redirectUri) return null;
      if (parsed.scope !== clientScopeTemplate(this.options.cid)) return null;
      return {
        clientId: parsed.clientId,
        redirectUri: parsed.redirectUri,
        scope: parsed.scope,
        registeredAt: typeof parsed.registeredAt === 'number' ? parsed.registeredAt : 0,
      };
    } catch {
      return null;
    }
  }

  private saveRegistration(registration: ClientRegistration): void {
    const store = this.localStore;
    if (!store) {
      throw new SlotSyncError(
        'Local storage is unavailable; cannot persist dynamic client registration.',
        { code: 'storage_unavailable' },
      );
    }
    try {
      store.setItem(this.registrationKey, JSON.stringify(registration));
    } catch {
      throw new SlotSyncError(
        'Local storage is unavailable; cannot persist dynamic client registration.',
        { code: 'storage_unavailable' },
      );
    }
  }

  private get localStore(): Storage | null {
    return this.environment.localStorage();
  }

  private get sessionStore(): Storage | null {
    return this.environment.sessionStorage();
  }

  private readStoredTokens(): StoredTokens | null {
    const raw = this.localStore?.getItem(this.tokenKey);
    if (!raw) return null;

    try {
      const parsed = JSON.parse(raw) as Partial<StoredTokens>;
      if (typeof parsed.accessToken !== 'string' || parsed.accessToken.length === 0) return null;
      return {
        accessToken: parsed.accessToken,
        refreshToken: typeof parsed.refreshToken === 'string' ? parsed.refreshToken : undefined,
        expiresAt: typeof parsed.expiresAt === 'number' ? parsed.expiresAt : undefined,
        scope: typeof parsed.scope === 'string' ? parsed.scope : undefined,
      };
    } catch {
      return null;
    }
  }

  private saveStoredTokens(tokens: StoredTokens): void {
    try {
      this.localStore?.setItem(this.tokenKey, JSON.stringify(tokens));
    } catch {
      // Storage can be unavailable (privacy mode / quota); the in-memory token
      // still works for this page lifetime.
    }
  }

  private removeStoredTokens(): void {
    try {
      this.localStore?.removeItem(this.tokenKey);
    } catch {
      // Ignore storage failures.
    }
  }

  private readPkce(): PkceEntry | null {
    const raw = this.sessionStore?.getItem(this.pkceKey);
    if (!raw) return null;

    try {
      const parsed = JSON.parse(raw) as Partial<PkceEntry>;
      if (
        typeof parsed.verifier !== 'string' ||
        typeof parsed.state !== 'string' ||
        typeof parsed.redirectUri !== 'string' ||
        typeof parsed.returnTo !== 'string' ||
        typeof parsed.createdAt !== 'number'
      ) {
        return null;
      }
      return {
        verifier: parsed.verifier,
        state: parsed.state,
        redirectUri: parsed.redirectUri,
        returnTo: parsed.returnTo,
        createdAt: parsed.createdAt,
      };
    } catch {
      return null;
    }
  }

  private writePkce(entry: PkceEntry): void {
    const store = this.sessionStore;
    if (!store) {
      throw new SlotSyncError('Session storage is unavailable; cannot start PKCE login.', {
        code: 'storage_unavailable',
      });
    }

    try {
      store.setItem(this.pkceKey, JSON.stringify(entry));
    } catch {
      throw new SlotSyncError('Session storage is unavailable; cannot start PKCE login.', {
        code: 'storage_unavailable',
      });
    }
  }

  private removePkce(): void {
    try {
      this.sessionStore?.removeItem(this.pkceKey);
    } catch {
      // Ignore storage failures.
    }
  }
}
