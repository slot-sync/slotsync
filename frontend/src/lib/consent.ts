import { requestJson } from './api.js';

/// 授权页上下文（backend `oauth/ConsentController` 的 JSON 分支）。
export interface ConsentPermission {
  cid: string;
  read: boolean;
  write: boolean;
  granted_read: boolean;
  granted_write: boolean;
  /// 该 cid 是否已在用户自己的客户端登记里（已登记的 cid 沿用已保存的策略，授权页不新建）。
  existing: boolean;
}

export interface ConsentContext {
  client_id: string;
  client_name: string;
  username: string;
  state: string;
  redirect_uri: string;
  permissions: ConsentPermission[];
  previously_granted: string[];
  policy: string | null;
  csrf_token: string;
  action: string;
}

export interface ApproveFields {
  _csrf: string;
  client_id: string;
  state: string;
  scope: string[];
}

export interface ApproveResult {
  decision: string;
  action: string;
  method: string;
  fields: ApproveFields;
  /// 本次按提交的策略新建的 cid。
  created_cids: string[];
  /// 沿用已保存策略（未新建）的 cid。
  existing_cids: string[];
}

export interface DenyResult {
  decision: string;
  redirect: string;
}

/// 读取授权上下文；未登录时后端返回 401 JSON。
export function fetchConsentContext(clientId: string, state: string): Promise<ConsentContext> {
  const query = new URLSearchParams({ client_id: clientId, state });
  return requestJson<ConsentContext>(`/oauth2/consent?${query.toString()}`);
}

export interface ConsentDecisionInput {
  clientId: string;
  /// OAuth `state`（命名避开 Svelte 的 `$state`  rune）。
  oauthState: string;
  csrfToken: string;
}

/// 同意授权：后端返回要提交到 `/oauth2/authorize` 的表单字段。
export function approveConsent(
  input: ConsentDecisionInput & { scopes: string[]; policy: string | null },
): Promise<ApproveResult> {
  return requestJson<ApproveResult>('/oauth2/consent', {
    method: 'POST',
    headers: { 'X-CSRF-TOKEN': input.csrfToken },
    body: {
      decision: 'approve',
      client_id: input.clientId,
      state: input.oauthState,
      scopes: input.scopes,
      policy: input.policy,
    },
  });
}

/// 拒绝授权：后端返回带 error=access_denied 的回跳地址。
export function denyConsent(input: ConsentDecisionInput): Promise<DenyResult> {
  return requestJson<DenyResult>('/oauth2/consent', {
    method: 'POST',
    headers: { 'X-CSRF-TOKEN': input.csrfToken },
    body: { decision: 'deny', client_id: input.clientId, state: input.oauthState },
  });
}

function hiddenInput(name: string, value: string): HTMLInputElement {
  const input = document.createElement('input');
  input.type = 'hidden';
  input.name = name;
  input.value = value;
  return input;
}

/// 把后端返回的字段以表单 POST 提交到 `/oauth2/authorize`，浏览器随之跳转回客户端。
export function submitAuthorizationForm(result: ApproveResult): void {
  const form = document.createElement('form');
  form.method = result.method || 'POST';
  form.action = result.action;
  for (const [name, value] of Object.entries(result.fields)) {
    if (Array.isArray(value)) {
      for (const item of value) form.appendChild(hiddenInput(name, String(item)));
    } else {
      form.appendChild(hiddenInput(name, String(value)));
    }
  }
  document.body.appendChild(form);
  form.submit();
}
