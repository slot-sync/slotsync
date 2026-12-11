/// 开发期 Vite 代理的 SPA 回退判定。
///
/// `/oauth2/consent` 有两种用法：浏览器导航要 SPA 外壳（登录/注册页兼作 OAuth 授权页），
/// XHR 要后端 JSON 上下文。其余 `/oauth2/**`（尤其 `/oauth2/authorize`）必须回到后端：
/// 那里的 `state`、`policy` 等授权参数由 SAS 处理，被 SPA 回退吃掉就等于授权请求丢了，
/// 浏览器拿到的是一张没有授权信息的空壳页。
///
/// `/login`、`/register` 由 Vite 自带的 SPA 回退处理，不经过代理规则。
export function spaFallbackPath(url: string | undefined, accept: string | undefined): string | null {
  if (!accept || !accept.includes('text/html')) {
    return null;
  }
  const path = (url ?? '').split('?')[0];
  return path === '/oauth2/consent' ? '/index.html' : null;
}
