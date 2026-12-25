/// 判断地址栏是否是 OAuth 授权回调（成功或失败）。
export function hasOAuthCallback(search: string): boolean {
  const params = new URLSearchParams(search);
  return params.has('code') || params.has('error');
}

/// 槽位面板挂载时是否应自动发起连接：
/// - 存在与所选空间一致的 pending 标记（回调页整页跳转后回到控制台）；
/// - 或当前就在 OAuth 回调页。
export function shouldAutoConnect(
  selectedCid: string,
  pendingCid: string | null,
  search: string,
): boolean {
  if (!selectedCid) return false;
  return pendingCid === selectedCid || hasOAuthCallback(search);
}
