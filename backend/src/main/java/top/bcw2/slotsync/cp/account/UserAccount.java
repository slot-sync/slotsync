package top.bcw2.slotsync.cp.account;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 账号领域对象（控制面库 app_user 一行）。
public record UserAccount(String id, String email, String passwordHash, Instant createdAt) {

    public String createdAtText() {
        return Timestamps.format(this.createdAt);
    }
}