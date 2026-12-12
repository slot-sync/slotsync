package top.bcw2.slotsync.cp.account;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;

/// 改邮箱：往**新**地址发确认信，持链接确认后才换过去。
///
/// 「完成」的定义是新地址被验证：确认动作本身就把 `email_verified` 置真，
/// 因此改邮箱不需要第二次验证。代码里的选择（写在 `control-plane-v1.md` §2）：
/// 不要求旧地址确认，也不吊销现有会话与令牌——地址是恢复通道，不是凭证。
/// 确认时若新地址已被别人占用 → 409，令牌已消费，需要重新发起。
@Service
public class EmailChangeService {

    private final UserRepository users;

    private final AccountTokens tokens;

    private final AccountMailer mailer;

    private final AuthHardeningProperties properties;

    private final TransactionTemplate tx;

    private Clock clock = Clock.systemUTC();

    public EmailChangeService(UserRepository users, AccountTokens tokens, AccountMailer mailer,
            AuthHardeningProperties properties, TransactionTemplate cpTransactionTemplate) {
        this.users = users;
        this.tokens = tokens;
        this.mailer = mailer;
        this.properties = properties;
        this.tx = cpTransactionTemplate;
    }

    public void request(String userId, String newEmail) {
        UserAccount account = this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        String normalized = Emails.normalize(newEmail);
        if (normalized.equals(account.email())) {
            throw ApiException.invalid("new address is the same as the current one");
        }
        if (this.users.findByNormalizedEmail(normalized).isPresent()) {
            throw ApiException.conflict("email already registered");
        }
        String raw = this.tokens.issue(userId, AccountTokenPurpose.EMAIL_CHANGE,
                this.properties.getVerificationTokenTtl(), normalized);
        this.mailer.sendEmailChange(normalized, raw);
    }

    public void confirm(String rawToken) {
        AccountToken token = this.tokens.consume(rawToken, AccountTokenPurpose.EMAIL_CHANGE);
        UserAccount account = this.users.findById(token.userId())
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        String newEmail = token.newEmail();
        if (newEmail == null || newEmail.isBlank()) {
            throw ApiException.invalid("token has no target address");
        }
        if (this.users.findByNormalizedEmail(newEmail).isPresent()) {
            throw ApiException.conflict("email already registered");
        }
        Instant now = this.clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        try {
            this.tx.executeWithoutResult(status -> {
                this.users.updateEmail(account.id(), newEmail);
                this.users.markEmailVerified(account.id(), now);
                this.tokens.invalidateOutstanding(account.id(), AccountTokenPurpose.EMAIL_CHANGE);
            });
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw ApiException.conflict("email already registered");
        }
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}