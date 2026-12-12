package top.bcw2.slotsync.cp.account;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 账号领域对象（控制面库 app_user 一行）。
///
/// p2 起多了三件事：验证状态（待验证账号只能登录/授权，不能读资源）、TOTP 第二因素、
/// 以及 passkey 凭证挂在 user_id 上（见 {@link top.bcw2.slotsync.cp.passkey}）。
public record UserAccount(String id, String email, String passwordHash, Instant createdAt,
        boolean emailVerified, Instant emailVerifiedAt, TotpState totp) {

    /// 第二因素状态：`secret` 为空 = 未启用；`activatedAt` 为空 = 已生成但未确认。
    public record TotpState(String secret, Instant activatedAt) {

        public static TotpState none() {
            return new TotpState(null, null);
        }

        public boolean enrolled() {
            return this.secret != null && !this.secret.isBlank();
        }

        public boolean activated() {
            return enrolled() && this.activatedAt != null;
        }
    }

    /// 兼容 p1 的四参构造：历史账号恒为已验证、无 TOTP。
    public UserAccount(String id, String email, String passwordHash, Instant createdAt) {
        this(id, email, passwordHash, createdAt, true, null, TotpState.none());
    }

    public String createdAtText() {
        return Timestamps.format(this.createdAt);
    }

    public boolean pendingVerification() {
        return !this.emailVerified;
    }
}