import { describe, expect, it } from 'vitest';
import {
  decodeBase64Url,
  isLocalTarget,
  readAuthorizationRequest,
  readContinueTarget,
} from '../src/lib/target.js';

describe('isLocalTarget', () => {
  it('接受站内绝对路径', () => {
    expect(isLocalTarget('/login')).toBe(true);
    expect(isLocalTarget('/oauth2/authorize?client_id=app')).toBe(true);
  });

  it('拒绝站外与协议相对地址', () => {
    expect(isLocalTarget('https://evil.example/x')).toBe(false);
    expect(isLocalTarget('//evil.example/x')).toBe(false);
    expect(isLocalTarget('/\\evil.example')).toBe(false);
    expect(isLocalTarget('login')).toBe(false);
  });
});

describe('readContinueTarget', () => {
  it('读取 continue 参数', () => {
    expect(readContinueTarget('?continue=%2Foauth2%2Fauthorize%3Fx%3D1')).toBe('/oauth2/authorize?x=1');
  });

  it('忽略站外目标', () => {
    expect(readContinueTarget('?continue=https%3A%2F%2Fevil.example')).toBeNull();
    expect(readContinueTarget('')).toBeNull();
  });
});

describe('decodeBase64Url', () => {
  it('解码 base64url 文本', () => {
    expect(decodeBase64Url('eyJ2IjoxfQ')).toBe('{"v":1}');
  });

  it('返回 null 而不是抛错', () => {
    expect(decodeBase64Url('!!!')).toBeNull();
  });
});

describe('readAuthorizationRequest', () => {
  it('提取 client_id / scope / policy', () => {
    const policy = btoa(JSON.stringify({ v: 1 }))
      .replace(/\+/g, '-')
      .replace(/\//g, '_')
      .replace(/=+$/, '');
    const target = `/oauth2/authorize?client_id=app&scope=client%3Aa%3Aread%20client%3Aa%3Awrite&policy=${policy}`;
    const summary = readAuthorizationRequest(target);
    expect(summary.clientId).toBe('app');
    expect(summary.scopes).toEqual(['client:a:read', 'client:a:write']);
    expect(summary.policy).toBe('{"v":1}');
  });

  it('缺少参数时返回空摘要', () => {
    const summary = readAuthorizationRequest('/oauth2/authorize');
    expect(summary.clientId).toBeNull();
    expect(summary.scopes).toEqual([]);
    expect(summary.policy).toBeNull();
  });
});
