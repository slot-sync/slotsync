/// cid 作用域格式（backend `oauth/CidScopes`）：`client:<cid>:read` / `client:<cid>:write`。
const CID_PATTERN = /^[A-Za-z0-9._-]{1,128}$/;
const SCOPE_PATTERN = /^client:([A-Za-z0-9._-]{1,128}):(read|write)$/;

export type Access = 'read' | 'write';

export interface ScopeRef {
  cid: string;
  access: Access;
  scope: string;
}

export function isCid(cid: string): boolean {
  return CID_PATTERN.test(cid);
}

export function parseScope(scope: string): ScopeRef | null {
  const match = SCOPE_PATTERN.exec(scope);
  if (!match) return null;
  return { cid: match[1] as string, access: match[2] as Access, scope };
}

export function readScope(cid: string): string {
  return `client:${cid}:read`;
}

export function writeScope(cid: string): string {
  return `client:${cid}:write`;
}

export interface CidAccess {
  cid: string;
  read: boolean;
  write: boolean;
}

/// 按 cid 聚合 scope 列表；`write` 蕴含 `read`。
export function groupScopes(scopes: string[]): CidAccess[] {
  const grouped = new Map<string, CidAccess>();
  for (const scope of scopes) {
    const parsed = parseScope(scope);
    if (!parsed) continue;
    const current = grouped.get(parsed.cid) ?? { cid: parsed.cid, read: false, write: false };
    if (parsed.access === 'read') current.read = true;
    if (parsed.access === 'write') {
      current.write = true;
      current.read = true;
    }
    grouped.set(parsed.cid, current);
  }
  return [...grouped.values()].sort((left, right) => left.cid.localeCompare(right.cid));
}

/// scope 的中文说明。
export function describeScope(scope: string): string {
  const parsed = parseScope(scope);
  if (!parsed) return scope;
  return parsed.access === 'read'
    ? `读取 ${parsed.cid} 的数据`
    : `写入 ${parsed.cid} 的数据`;
}
