import { NetworkError, SlotSyncError } from './errors.js';

export interface ClientRegistration {
  clientId: string;
  redirectUri: string;
  scope: string;
  registeredAt: number;
}

export interface ClientRegistrationOptions {
  baseUrl: string;
  redirectUri: string;
  cid: string;
  userAgent?: string;
}

interface RegistrationResponse {
  client_id?: unknown;
}

/** Scope template registered for this single-cid SDK instance. */
export function clientScopeTemplate(cid: string): string {
  return `client:${cid}:read client:${cid}:write`;
}

/**
 * Register a public OAuth client with RFC 7591 dynamic client registration.
 * The returned client_id must be persisted by the caller so reloads and the
 * authorization callback reuse the same registration.
 */
export async function registerClient(
  options: ClientRegistrationOptions,
): Promise<ClientRegistration> {
  const scope = clientScopeTemplate(options.cid);
  let response: Response;
  try {
    response = await fetch(new URL('/oauth2/register', options.baseUrl).toString(), {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        ...(options.userAgent ? { 'User-Agent': options.userAgent } : {}),
      },
      body: JSON.stringify({
        redirect_uris: [options.redirectUri],
        scope,
        token_endpoint_auth_method: 'none',
        grant_types: ['authorization_code', 'refresh_token'],
        response_types: ['code'],
      }),
      cache: 'no-store',
    });
  } catch (cause) {
    throw new NetworkError('OAuth client registration request failed.', { cause });
  }

  if (!response.ok) {
    let code = 'registration_failed';
    let description = response.statusText || 'OAuth client registration failed';
    try {
      const body = (await response.json()) as {
        error?: unknown;
        error_description?: unknown;
      };
      if (typeof body.error === 'string') code = body.error;
      if (typeof body.error_description === 'string') description = body.error_description;
    } catch {
      // Keep the HTTP status text.
    }
    throw new SlotSyncError(description, { code, status: response.status });
  }

  const body = (await response.json().catch(() => null)) as RegistrationResponse | null;
  if (!body || typeof body.client_id !== 'string' || body.client_id.length === 0) {
    throw new SlotSyncError('Client registration response returned no client_id.', {
      code: 'invalid_response',
    });
  }

  return {
    clientId: body.client_id,
    redirectUri: options.redirectUri,
    scope,
    registeredAt: Date.now(),
  };
}
