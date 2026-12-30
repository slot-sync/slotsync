import { afterEach, describe, expect, it, vi } from 'vitest';
import { grantShare, listIncomingShares, revokeShare, sharePermissions } from '../src/lib/sharing.js';

afterEach(() => vi.unstubAllGlobals());

describe('sharing API', () => {
  it('discovers incoming shares through the session API', async () => {
    const fetchMock = vi.fn(async () => new Response('[]', { status: 200 }));
    vi.stubGlobal('fetch', fetchMock);
    await expect(listIncomingShares()).resolves.toEqual([]);
    expect(fetchMock).toHaveBeenCalledWith('/cp/v1/shared', expect.objectContaining({ method: 'GET' }));
  });

  it('maps grant and revoke requests to the owner-only endpoints', async () => {
    const calls: Array<{ path: string; init: RequestInit }> = [];
    vi.stubGlobal('fetch', async (path: string, init: RequestInit) => {
      calls.push({ path, init });
      return new Response('{}', { status: 200 });
    });
    await grantShare('team/a', { email: 'b@example.com', sidPrefix: 'pub/', write: true });
    expect(calls[0].path).toBe('/cp/v1/clients/team%2Fa/shares');
    expect(JSON.parse(String(calls[0].init.body))).toMatchObject({
      email: 'b@example.com', sid_prefix: 'pub/', write: true,
    });
    await revokeShare('team/a', 'share/1');
    expect(calls[1]).toMatchObject({ path: '/cp/v1/clients/team%2Fa/shares/share%2F1', init: { method: 'DELETE' } });
  });
});

describe('sharePermissions', () => {
  it('shows the effective permissions', () => {
    expect(sharePermissions({ canRead: true, canWrite: true, canDelete: false })).toBe('读取 / 写入');
    expect(sharePermissions({ canRead: true, canWrite: true, canDelete: true })).toBe('读取 / 写入 / 删除');
  });
});
