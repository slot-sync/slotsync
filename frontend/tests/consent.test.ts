import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  approveConsent,
  denyConsent,
  fetchConsentContext,
  submitAuthorizationForm,
  type ConsentContext,
} from '../src/lib/consent.js';

/// 授权页前端与后端 `oauth/ConsentController` 的接口约定：
/// 上下文走 GET（Accept: application/json），确认决定走 POST（带 CSRF 头），
/// 同意后用隐藏表单 POST 回 `/oauth2/authorize`，浏览器随之跳回客户端。

interface FetchCall {
  url: string;
  init: RequestInit;
}

function stubFetch(payload: unknown): FetchCall[] {
  const calls: FetchCall[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return {
      ok: true,
      status: 200,
      json: async () => payload,
      text: async () => JSON.stringify(payload),
    } as unknown as Response;
  });
  return calls;
}

function headersOf(call: FetchCall): Record<string, string> {
  return (call.init.headers ?? {}) as Record<string, string>;
}

function bodyOf(call: FetchCall): Record<string, unknown> {
  return JSON.parse(String(call.init.body)) as Record<string, unknown>;
}

const CONTEXT: ConsentContext = {
  client_id: 'webui',
  client_name: 'SlotSync WebUI',
  username: 'user-1',
  state: 'state-1',
  redirect_uri: 'https://app.example.com/callback',
  permissions: [{ cid: 'cid-1', read: true, write: false, granted_read: false, granted_write: false, existing: false }],
  previously_granted: [],
  policy: '{"v":1}',
  csrf_token: 'csrf-1',
  action: '/oauth2/authorize',
};

/// 极简 DOM 替身：`submitAuthorizationForm` 只用到 createElement/appendChild/submit。
class FakeNode {
  children: FakeNode[] = [];
  type = '';
  name = '';
  value = '';
  method = '';
  action = '';
  submitted = false;

  appendChild(child: FakeNode): FakeNode {
    this.children.push(child);
    return child;
  }

  submit(): void {
    this.submitted = true;
  }
}

function stubDocument(): { body: FakeNode; created: Map<string, FakeNode[]> } {
  const body = new FakeNode();
  const created = new Map<string, FakeNode[]>();
  vi.stubGlobal('document', {
    body,
    createElement(tag: string): FakeNode {
      const node = new FakeNode();
      const bucket = created.get(tag) ?? [];
      bucket.push(node);
      created.set(tag, bucket);
      return node;
    },
  });
  return { body, created };
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('fetchConsentContext', () => {
  it('用 GET + JSON Accept 读取授权上下文', async () => {
    const calls = stubFetch(CONTEXT);

    const context = await fetchConsentContext('webui', 'state-1');

    expect(calls).toHaveLength(1);
    expect(calls[0].url).toBe('/oauth2/consent?client_id=webui&state=state-1');
    expect(calls[0].init.method).toBe('GET');
    expect(headersOf(calls[0])['Accept']).toBe('application/json');
    expect(calls[0].init.credentials).toBe('same-origin');
    expect(context.csrf_token).toBe('csrf-1');
    expect(context.permissions[0].cid).toBe('cid-1');
  });
});

describe('approveConsent', () => {
  it('提交勾选的 scope 与确认后的策略，并带上 CSRF 令牌', async () => {
    const calls = stubFetch({
      decision: 'approve',
      action: '/oauth2/authorize',
      method: 'POST',
      fields: { _csrf: 'csrf-1', client_id: 'webui', state: 'state-1', scope: ['client:cid-1:read'] },
    });

    await approveConsent({
      clientId: 'webui',
      oauthState: 'state-1',
      csrfToken: 'csrf-1',
      scopes: ['client:cid-1:read'],
      policy: '{"v":1,"retention":{"days":30}}',
    });

    expect(calls).toHaveLength(1);
    expect(calls[0].url).toBe('/oauth2/consent');
    expect(calls[0].init.method).toBe('POST');
    expect(headersOf(calls[0])['X-CSRF-TOKEN']).toBe('csrf-1');
    expect(bodyOf(calls[0])).toEqual({
      decision: 'approve',
      client_id: 'webui',
      state: 'state-1',
      scopes: ['client:cid-1:read'],
      policy: '{"v":1,"retention":{"days":30}}',
    });
  });
});

describe('denyConsent', () => {
  it('提交拒绝决定', async () => {
    const calls = stubFetch({ decision: 'deny', redirect: 'https://app.example.com/cb?error=access_denied' });

    const result = await denyConsent({ clientId: 'webui', oauthState: 'state-1', csrfToken: 'csrf-1' });

    expect(calls[0].init.method).toBe('POST');
    expect(bodyOf(calls[0])).toEqual({ decision: 'deny', client_id: 'webui', state: 'state-1' });
    expect(result.redirect).toContain('error=access_denied');
  });
});

describe('submitAuthorizationForm', () => {
  it('用隐藏表单 POST 回授权端点（scope 数组展开成多个同名字段）', () => {
    const { body, created } = stubDocument();

    submitAuthorizationForm({
      decision: 'approve',
      action: '/oauth2/authorize',
      method: 'POST',
      fields: {
        _csrf: 'csrf-1',
        client_id: 'webui',
        state: 'state-1',
        scope: ['client:cid-1:read', 'client:cid-1:write'],
      },
      created_cids: ['cid-1'],
      existing_cids: [],
    });

    const form = created.get('form')?.[0];
    expect(form).toBeDefined();
    expect(form?.method).toBe('POST');
    expect(form?.action).toBe('/oauth2/authorize');
    expect(form?.submitted).toBe(true);
    expect(body.children).toContain(form);

    const inputs = created.get('input') ?? [];
    expect(inputs.map((input) => input.name)).toEqual(['_csrf', 'client_id', 'state', 'scope', 'scope']);
    expect(inputs.map((input) => input.value)).toEqual([
      'csrf-1',
      'webui',
      'state-1',
      'client:cid-1:read',
      'client:cid-1:write',
    ]);
    expect(inputs.every((input) => input.type === 'hidden')).toBe(true);
  });
});
