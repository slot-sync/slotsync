import { mkdtempSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createServer, type Server, type ServerResponse } from 'node:http';
import { afterEach, describe, expect, it } from 'vitest';

import { DEFAULT_POLICY } from '../src/policy-config.js';
import { createNodeSlotSync } from '../src/node/index.js';
import { FileValueCache, MemoryValueCache } from '../src/node/cache.js';

const UA = 'CLI/test (linux; x64) slotsyncjs/test';

interface MockGateway {
  server: Server;
  url: string;
  tokenUserAgents: string[];
  dataUserAgents: string[];
  close(): Promise<void>;
  streamClosed(): Promise<void>;
}

async function startGateway(): Promise<MockGateway> {
  const values = new Map<string, { bytes: Buffer; version: number }>();
  const tokenUserAgents: string[] = [];
  const dataUserAgents: string[] = [];
  let stream: ServerResponse | undefined;
  let streamClose: (() => void) | undefined;
  const streamClosed = new Promise<void>((resolve) => {
    streamClose = resolve;
  });

  const server = createServer((request, response) => {
    const url = new URL(request.url ?? '/', 'http://localhost');
    const ua = request.headers['user-agent'] ?? '';

    if (request.method === 'POST' && url.pathname === '/oauth2/register') {
      tokenUserAgents.push(ua);
      response.writeHead(201, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ client_id: 'node-client' }));
      return;
    }
    if (request.method === 'GET' && url.pathname === '/oauth2/authorize') {
      const target = new URL(url.searchParams.get('redirect_uri') ?? '');
      target.searchParams.set('code', 'code-1');
      target.searchParams.set('state', url.searchParams.get('state') ?? '');
      response.writeHead(302, { Location: target.toString() });
      response.end();
      return;
    }
    if (request.method === 'POST' && url.pathname === '/oauth2/token') {
      tokenUserAgents.push(ua);
      let body = '';
      request.on('data', (chunk) => {
        body += chunk;
      });
      request.on('end', () => {
        const grant = new URLSearchParams(body).get('grant_type');
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(
          JSON.stringify({
            access_token: grant === 'refresh_token' ? 'access-2' : 'access-1',
            refresh_token: 'refresh-1',
            // Force one refresh on the first data call so the test proves the
            // same CLI label is frozen again on the refresh request.
            expires_in: grant === 'refresh_token' ? 3600 : 0,
          }),
        );
      });
      return;
    }
    if (request.method === 'POST' && url.pathname === '/oauth2/revoke') {
      response.writeHead(200);
      response.end();
      return;
    }

    dataUserAgents.push(ua);
    if (request.headers.authorization !== 'Bearer access-2') {
      response.writeHead(401, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ error: 'invalid_token' }));
      return;
    }
    if (url.pathname === '/dp/v1/clients/test/events') {
      response.writeHead(200, {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-cache',
      });
      response.write('event: ready\ndata: {}\n\n');
      stream = response;
      request.on('close', () => streamClose?.());
      return;
    }
    if (url.pathname === '/dp/v1/clients/test/policy') {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify(DEFAULT_POLICY));
      return;
    }
    if (url.pathname === '/dp/v1/clients/test/slots') {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(
        JSON.stringify({
          slots: [...values.entries()].map(([sid, entry]) => ({
            sid,
            version: entry.version,
            incarnation: 1,
            size: entry.bytes.length,
            updated_at: new Date().toISOString(),
          })),
          total: values.size,
        }),
      );
      return;
    }
    const match = url.pathname.match(/^\/dp\/v1\/clients\/test\/slots\/([^/]+)$/);
    if (match) {
      const sid = decodeURIComponent(match[1]);
      if (request.method === 'PUT') {
        const chunks: Buffer[] = [];
        request.on('data', (chunk) => chunks.push(chunk));
        request.on('end', () => {
          const version = (values.get(sid)?.version ?? 0) + 1;
          values.set(sid, { bytes: Buffer.concat(chunks), version });
          response.writeHead(200, { 'Content-Type': 'application/json' });
          response.end(JSON.stringify({ version, incarnation: 1 }));
          stream?.write(
            `event: change\ndata: {"sid":"${sid}","op":"upsert","version":${version},"incarnation":1}\n\n`,
          );
        });
        return;
      }
      if (request.method === 'DELETE') {
        values.delete(sid);
        response.writeHead(204);
        response.end();
        return;
      }
      const entry = values.get(sid);
      if (!entry) {
        response.writeHead(404, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ error: 'slot_not_found' }));
        return;
      }
      response.writeHead(200, { ETag: `"1:${entry.version}"` });
      response.end(entry.bytes);
      return;
    }
    response.writeHead(404);
    response.end();
  });

  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const address = server.address();
  if (!address || typeof address === 'string') throw new Error('no test port');
  return {
    server,
    url: `http://127.0.0.1:${address.port}`,
    tokenUserAgents,
    dataUserAgents,
    close: () =>
      new Promise<void>((resolve) => {
        stream?.destroy();
        server.close(() => resolve());
        server.closeAllConnections();
      }),
    streamClosed: () => streamClosed,
  };
}

const cleanups: Array<() => void | Promise<void>> = [];
afterEach(async () => {
  for (const cleanup of cleanups.splice(0)) await cleanup();
});

describe('Node runtime (#33)', () => {
  it('runs auth, data, policy and subscriptions through a CLI loopback, and restores state after restart', async () => {
    const gateway = await startGateway();
    cleanups.push(() => gateway.close());
    const storage = mkdtempSync(join(tmpdir(), 'slotsync-node-'));
    cleanups.push(() => rmSync(storage, { recursive: true, force: true }));

    const options = {
      gatewayUrl: gateway.url,
      cid: 'test',
      storage,
      userAgent: UA,
      openBrowser: async (url: string) => {
        // The mock authorize endpoint redirects straight to the CLI receiver.
        await fetch(url);
      },
    };
    const client = await createNodeSlotSync(options);
    await client.auth.login();

    await client.put('a', 'one');
    // authorization_code + refresh_token: both carry the same CLI UA.
    expect(gateway.tokenUserAgents).toEqual([UA, UA, UA]);
    expect(gateway.dataUserAgents.every((ua) => ua === UA)).toBe(true);

    expect(Buffer.from((await client.get('a')) ?? []).toString()).toBe('one');
    expect((await client.list()).total).toBe(1);
    expect((await client.policy.get()).v).toBe(1);

    const received: string[] = [];
    const unsubscribe = client.subscribe('a', (value) => {
      if (value) received.push(Buffer.from(value).toString());
    });
    await new Promise<void>((resolve) => setTimeout(resolve, 50));
    await client.put('a', 'two');
    await new Promise<void>((resolve) => {
      const deadline = Date.now() + 2_000;
      const check = () => {
        if (received.includes('two') || Date.now() > deadline) resolve();
        else setTimeout(check, 10);
      };
      check();
    });
    expect(received).toContain('two');

    // Voluntary unsubscribe closes the SSE body; the server observes it.
    unsubscribe();
    await gateway.streamClosed();
    client.close();

    // A second process lifetime with the same store needs no fresh login and
    // can serve the cached value even while the gateway is unavailable.
    await gateway.close();
    const restarted = await createNodeSlotSync({ ...options, openBrowser: () => undefined });
    expect(restarted.auth.status).toBe('authenticated');
    expect(Buffer.from((await restarted.get('a')) ?? []).toString()).toBe('two');
    restarted.close();

    expect(readdirSync(storage)).toContain('state.json');
    expect(readdirSync(storage).some((name) => name.startsWith('cache-'))).toBe(true);
  }, 15_000);

  it('defaults to non-persistent state and applies the shared LRU limits', async () => {
    const cache = new MemoryValueCache({ maxEntries: 1, maxBytes: 100 });
    const entry = (sid: string, value: string) => ({
      sid,
      version: { incarnation: 1, version: 1 },
      value: new TextEncoder().encode(value),
      size: value.length,
      updated_at: new Date().toISOString(),
    });
    await cache.put(entry('a', '1'));
    await cache.put(entry('b', '2'));
    expect(await cache.get('a')).toBeNull();
    expect(Buffer.from((await cache.get('b'))?.value ?? []).toString()).toBe('2');

    const directory = mkdtempSync(join(tmpdir(), 'slotsync-cache-'));
    cleanups.push(() => rmSync(directory, { recursive: true, force: true }));
    const file = new FileValueCache(directory);
    await file.put(entry('persisted', 'value'));
    const reloaded = new FileValueCache(directory);
    expect(Buffer.from((await reloaded.get('persisted'))?.value ?? []).toString()).toBe('value');
  });
});
