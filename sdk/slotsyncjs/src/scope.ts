export interface ClientStorageScopeOptions {
  baseUrl: string;
  clientId?: string;
  cid: string;
  owner?: string;
  redirectUri: string;
}

/**
 * Stable storage scope for one SDK instance.
 *
 * With an explicit clientId this preserves the historical
 * `<clientId>.<cid>` key format. Without one, the scope is derived from the
 * gateway origin, cid, and redirect URI so tokens, PKCE state, the dynamic
 * client registration, and the cache stay isolated per application instance
 * before and after the registration round-trip.
 */
export function clientStorageScope(options: ClientStorageScopeOptions): string {
  const owner = options.owner ? `.${encodeURIComponent(options.owner)}` : '';
  if (options.clientId !== undefined) {
    return `${encodeURIComponent(options.clientId)}.${encodeURIComponent(options.cid)}${owner}`;
  }
  return [
    'dynamic',
    encodeURIComponent(options.baseUrl),
    encodeURIComponent(options.cid),
    encodeURIComponent(options.redirectUri),
  ].join(':') + owner;
}
