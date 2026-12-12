package top.bcw2.slotsync.cp.account;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.common.SecureTokens;
import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;

/// 一次性令牌的签发与消费。
///
/// 约定：明文只出现在邮件里，库中只有 SHA-256；同一用途重新签发会作废旧令牌；
/// 消费是原子的（`UPDATE ... WHERE consumed_at IS NULL`），并发点两次链接只有一次成功。
/// 有效期与重发上限来自 {@link AuthHardeningProperties}——它们是需求项，不是实现细节。
@Service
public class AccountTokens {

    private final AccountTokenRepository tokens;

    private final AuthHardeningProperties properties;

    private Clock clock = Clock.systemUTC();

    public AccountTokens(AccountTokenRepository tokens, AuthHardeningProperties properties) {
        this.tokens = tokens;
        this.properties = properties;
    }

    /// 签发一枚令牌并返回**明文**（只用于拼邮件链接）。
    public String issue(String userId, AccountTokenPurpose purpose, Duration ttl, String newEmail) {
        Instant now = this.clock.instant();
        this.tokens.invalidateOutstanding(userId, purpose, now);
        String raw = SecureTokens.newToken();
        this.tokens.insert(new AccountToken(UUID.randomUUID().toString(), userId, purpose,
                SecureTokens.hash(raw), newEmail, now.plus(ttl), null, now));
        return raw;
    }

    /// 消费一枚令牌；不存在 / 用错用途 / 过期 / 已用过 → 400（不再细分错误码，
    /// 客户端统一显示「链接无效或已过期」，避免把令牌状态当成探测面）。
    public AccountToken consume(String rawToken, AccountTokenPurpose purpose) {
        if (rawToken == null || rawToken.isBlank()) {
            throw ApiException.invalid("token is required");
        }
        AccountToken token = this.tokens.findByHash(SecureTokens.hash(rawToken.trim()))
                .orElseThrow(() -> ApiException.invalid("invalid or expired token"));
        if (token.purpose() != purpose) {
            throw ApiException.invalid("invalid token for this action");
        }
        Instant now = this.clock.instant();
        if (token.consumed()) {
            throw ApiException.invalid("token already used");
        }
        if (!token.expiresAt().isAfter(now)) {
            throw ApiException.invalid("token expired");
        }
        if (!this.tokens.consume(token.id(), now)) {
            throw ApiException.invalid("token already used");
        }
        return token;
    }

    public int issuedSince(String userId, AccountTokenPurpose purpose, Instant since) {
        return this.tokens.countIssuedSince(userId, purpose, since);
    }

    /// 作废该用户该用途下所有未消费的令牌（例如改邮箱成功后，旧确认链接一并失效）。
    public void invalidateOutstanding(String userId, AccountTokenPurpose purpose) {
        this.tokens.invalidateOutstanding(userId, purpose, this.clock.instant());
    }

    public void deleteAll(String userId) {
        this.tokens.deleteAll(userId);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    AuthHardeningProperties properties() {
        return this.properties;
    }
}