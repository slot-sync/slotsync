package top.bcw2.slotsync.cp.account;

import java.time.Instant;

/// account_token 一行。`tokenHash` 是 SHA-256 十六进制，明文只在邮件里出现一次。
///
/// `newEmail` 只对 {@link AccountTokenPurpose#EMAIL_CHANGE} 有值。
public record AccountToken(String id, String userId, AccountTokenPurpose purpose, String tokenHash,
        String newEmail, Instant expiresAt, Instant consumedAt, Instant createdAt) {

    public boolean consumed() {
        return this.consumedAt != null;
    }
}