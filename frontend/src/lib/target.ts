/// 站内跳转目标：只允许单斜杠开头的绝对路径（与后端 `common/ContinueTarget.isLocal` 同规则）。
export function isLocalTarget(target: string): boolean {
  if (!target.startsWith('/')) return false;
  if (target.startsWith('//')) return false;
  if (target.includes('\\')) return false;
  for (const char of target) {
    const code = char.codePointAt(0) ?? 0;
    if (code < 0x20 || code === 0x7f) return false;
  }
  return true;
}

/// 从查询串里取 `continue` 参数；非站内目标返回 null。
export function readContinueTarget(search: string): string | null {
  const value = new URLSearchParams(search).get('continue');
  if (!value) return null;
  return isLocalTarget(value) ? value : null;
}

/// 登录页地址：把当前站内路径与查询参数作为 continue，登录后回到原处。
export function loginTarget(pathname: string, search: string): string {
  const current = `${pathname}${search}`;
  return isLocalTarget(current) ? `/login?continue=${encodeURIComponent(current)}` : '/login';
}

/// base64url 解码（授权请求里的 `policy` 参数）。
export function decodeBase64Url(value: string): string | null {
  try {
    const normalized = value.replace(/-/g, '+').replace(/_/g, '/');
    const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4);
    const binary = atob(padded);
    const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0));
    return new TextDecoder().decode(bytes);
  } catch {
    return null;
  }
}

/// 授权请求摘要：登录页用它提示「谁在请求什么权限」。
export interface AuthorizationSummary {
  clientId: string | null;
  scopes: string[];
  policy: string | null;
  redirectUri: string | null;
}

/// 从授权请求 URL（`/oauth2/authorize?...`）里提取摘要信息。
export function readAuthorizationRequest(target: string): AuthorizationSummary {
  const empty: AuthorizationSummary = { clientId: null, scopes: [], policy: null, redirectUri: null };
  let url: URL;
  try {
    url = new URL(target, 'http://localhost');
  } catch {
    return empty;
  }
  const scope = url.searchParams.get('scope');
  const policy = url.searchParams.get('policy');
  return {
    clientId: url.searchParams.get('client_id'),
    scopes: scope ? scope.split(/\s+/).filter((item) => item.length > 0) : [],
    policy: policy ? decodeBase64Url(policy) : null,
    redirectUri: url.searchParams.get('redirect_uri'),
  };
}
