package top.bcw2.slotsync.cp.account;

/// 一次性令牌的用途。三件事共用 `account_token` 表，靠这一列区分，
/// 令牌串本身在不同用途之间不可互用（验证链接不能当重置链接）。
public enum AccountTokenPurpose {

    /// 验证账号地址（注册后发送，或待验证账号重发）。
    EMAIL_VERIFICATION,

    /// 自助重置密码。
    PASSWORD_RESET,

    /// 变更邮箱：令牌指向新地址，确认后地址才算数。
    EMAIL_CHANGE
}