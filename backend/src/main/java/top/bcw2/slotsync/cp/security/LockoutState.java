package top.bcw2.slotsync.cp.security;

import java.time.Instant;

/// 账号级锁定状态（account_lockout 一行）。
///
/// `lockedUntil` 非空即「曾经或正在锁定」；是否仍然生效由 {@link LockoutService} 结合
/// 配置判断（关闭自动释放时，过期的 lockedUntil 依然算锁定，直到运维解锁）。
public record LockoutState(String userId, int failures, Instant lockedUntil, Instant lastFailureAt) {
}