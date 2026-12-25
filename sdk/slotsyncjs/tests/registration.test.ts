import { afterEach, describe, expect, it, vi } from 'vitest';
import { NetworkError, SlotSyncError } from '../src/errors.js';
import { clientScopeTemplate, registerClient } from '../src/registration.js';

const options = {
  baseUrl: 'https://api.test',
  redirectUri: 'https://app.test/callback',
  cid: 'cid-1',
};

function json(body: unknown, status = 201, statusText = 'Created'): Response {
  return new Response(JSON.stringify(body), {
    status,
    statusText,
    headers: { 'Content-Type': 'application/json' },
  });
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('clientScopeTemplate', () => {
  it('requests read and write access for exactly one cid', () => {
    expect(clientScopeTemplate('cid-1')).toBe('client:cid-1:read client:cid-1:write');
  });
});

describe('registerClient', () => {
  it('posts a public-client registration and returns the persisted metadata', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json({ client_id: 'dyn-client' }));
    vi.stubGlobal('fetch', fetchMock);
    const now = vi.spyOn(Date, 'now').mockReturnValue(1_700_000_000_000);

    const registration = await registerClient(options);

    expect(fetchMock).toHaveBeenCalledOnce();
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('https://api.test/oauth2/register');
    expect(init.method).toBe('POST');
    expect(init.cache).toBe('no-store');
    expect(init.headers).toEqual({
      'Content-Type': 'application/json',
      Accept: 'application/json',
    });
    expect(JSON.parse(String(init.body))).toEqual({
      redirect_uris: ['https://app.test/callback'],
      scope: 'client:cid-1:read client:cid-1:write',
      token_endpoint_auth_method: 'none',
      grant_types: ['authorization_code', 'refresh_token'],
      response_types: ['code'],
    });
    expect(registration).toEqual({
      clientId: 'dyn-client',
      redirectUri: options.redirectUri,
      scope: 'client:cid-1:read client:cid-1:write',
      registeredAt: 1_700_000_000_000,
    });
    expect(now).toHaveBeenCalled();
  });

  it('surfaces the OAuth error code and description from a rejected registration', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        json({ error: 'invalid_redirect_uri', error_description: 'redirect not allowed' }, 400, 'Bad Request'),
      ),
    );

    await expect(registerClient(options)).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'invalid_redirect_uri',
      status: 400,
      message: 'redirect not allowed',
    });
  });

  it('falls back to registration_failed and the status text for a non-JSON error', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(new Response('upstream down', { status: 503, statusText: 'Service Unavailable' })),
    );

    const error = await registerClient(options).catch((reason: unknown) => reason);

    expect(error).toBeInstanceOf(SlotSyncError);
    expect(error).toMatchObject({
      code: 'registration_failed',
      status: 503,
      message: 'Service Unavailable',
    });
  });

  it('keeps the status text when an error body has no description', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(json({ error: 'invalid_client_metadata' }, 400, 'Bad Request')),
    );

    await expect(registerClient(options)).rejects.toMatchObject({
      code: 'invalid_client_metadata',
      status: 400,
      message: 'Bad Request',
    });
  });

  it.each([
    ['a body without client_id', json({})],
    ['an empty client_id', json({ client_id: '' })],
    ['a non-string client_id', json({ client_id: 42 })],
    ['a non-JSON success body', new Response('not json', { status: 201 })],
  ])('rejects %s with invalid_response', async (_label, response) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response));

    await expect(registerClient(options)).rejects.toMatchObject({
      name: 'SlotSyncError',
      code: 'invalid_response',
    });
  });

  it('wraps a transport failure in NetworkError with the original cause', async () => {
    const cause = new TypeError('fetch failed');
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(cause));

    const error = await registerClient(options).catch((reason: unknown) => reason);

    expect(error).toBeInstanceOf(NetworkError);
    expect(error).toMatchObject({ code: 'network_error', message: 'OAuth client registration request failed.' });
    expect((error as NetworkError).cause).toBe(cause);
  });

  it('resolves the registration endpoint against the gateway base URL', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json({ client_id: 'dyn-client' }));
    vi.stubGlobal('fetch', fetchMock);

    await registerClient({ ...options, baseUrl: 'https://gateway.test/slotsync' });

    expect(fetchMock.mock.calls[0]?.[0]).toBe('https://gateway.test/oauth2/register');
  });
});
