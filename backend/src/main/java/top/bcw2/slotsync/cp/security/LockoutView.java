package top.bcw2.slotsync.cp.security;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 管理端看到的锁定条目。
public record LockoutView(String userId, String email, Instant lockedUntil) {

    public String lockedUntilText() {
        return this.lockedUntil == null ? null : Timestamps.format(this.lockedUntil);
    }
}