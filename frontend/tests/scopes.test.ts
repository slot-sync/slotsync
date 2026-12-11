import { describe, expect, it } from 'vitest';
import { groupScopes, isCid, parseScope, readScope, writeScope } from '../src/lib/scopes.js';

describe('parseScope', () => {
  it('解析 read / write 作用域', () => {
    expect(parseScope('client:notes:read')).toEqual({ cid: 'notes', access: 'read', scope: 'client:notes:read' });
    expect(parseScope('client:notes:write')).toEqual({ cid: 'notes', access: 'write', scope: 'client:notes:write' });
  });

  it('拒绝非法作用域', () => {
    expect(parseScope('openid')).toBeNull();
    expect(parseScope('client:notes:admin')).toBeNull();
    expect(parseScope('client::read')).toBeNull();
    expect(parseScope('client:notes')).toBeNull();
  });
});

describe('isCid', () => {
  it('接受字母数字与 . _ -', () => {
    expect(isCid('notes')).toBe(true);
    expect(isCid('my-app_1.0')).toBe(true);
  });

  it('拒绝其它字符与超长', () => {
    expect(isCid('')).toBe(false);
    expect(isCid('a b')).toBe(false);
    expect(isCid('a'.repeat(129))).toBe(false);
  });
});

describe('groupScopes', () => {
  it('按 cid 聚合并让 write 蕴含 read', () => {
    const grouped = groupScopes(['client:b:read', 'client:a:write']);
    expect(grouped).toEqual([
      { cid: 'a', read: true, write: true },
      { cid: 'b', read: true, write: false },
    ]);
  });

  it('忽略非法作用域', () => {
    expect(groupScopes(['openid', 'client:a:read'])).toEqual([{ cid: 'a', read: true, write: false }]);
  });
});

describe('scope 构造', () => {
  it('与后端 CidScopes 一致', () => {
    expect(readScope('notes')).toBe('client:notes:read');
    expect(writeScope('notes')).toBe('client:notes:write');
  });
});
