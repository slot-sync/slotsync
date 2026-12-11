import { describe, expect, it } from 'vitest';
import { spaFallbackPath } from '../dev-proxy.js';

/// 开发期代理的 SPA 回退判定（frontend/dev-proxy.ts）：
/// 只有 `/oauth2/consent` 的文档导航走 SPA 外壳，`/oauth2/authorize` 必须回到后端，
/// 否则授权请求的 state/policy 参数会被回退吃掉。

describe('spaFallbackPath', () => {
  it('同意页的文档导航交给 SPA 外壳', () => {
    expect(spaFallbackPath('/oauth2/consent?client_id=webui&state=abc', 'text/html,application/xhtml+xml')).toBe(
      '/index.html',
    );
  });

  it('同意页的 XHR 仍代理到后端', () => {
    expect(spaFallbackPath('/oauth2/consent?client_id=webui&state=abc', 'application/json')).toBeNull();
  });

  it('授权端点的文档导航必须回到后端', () => {
    expect(
      spaFallbackPath(
        '/oauth2/authorize?response_type=code&client_id=webui&state=abc&policy=eyJ2IjoxfQ',
        'text/html,application/xhtml+xml',
      ),
    ).toBeNull();
  });

  it('其它 /oauth2 路径也回到后端', () => {
    expect(spaFallbackPath('/oauth2/token', 'text/html')).toBeNull();
  });

  it('缺少 Accept 头时按后端处理', () => {
    expect(spaFallbackPath('/oauth2/consent', undefined)).toBeNull();
  });
});
