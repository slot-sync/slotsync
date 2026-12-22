/// Passkey 列表只在邮箱已验证时加载；返回空串表示尚未满足加载条件。
export function passkeysLoadKey(emailVerified: boolean, userId: string): string {
  return emailVerified ? userId : '';
}
