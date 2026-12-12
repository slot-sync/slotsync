package top.bcw2.slotsync.cp.account;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;

/// 邮箱验证的信件签发、链接消费与重发限流。
///
/// 三处入口：注册时自动发（`sendForNewAccount`）、登录后重发（`resend`）、
/// 以及持链接确认（`verify`）。重发上限落在「窗口内已签发数」上，
/// 所以窗口内的第一次注册信也计入——上限对整个人群一致，不因入口不同而变。
@Service
public class EmailVerificationService {

    private final UserRepository users;

    private final AccountTokens tokens;

    private final AccountMailer mailer;

    private final AuthHardeningProperties properties;

    private Clock clock = Clock.systemUTC();

    public EmailVerificationService(UserRepository users, AccountTokens tokens, AccountMailer mailer,
            AuthHardeningProperties properties) {
        this.users = users;
        this.tokens = tokens;
        this.mailer = mailer;
        this.properties = properties;
    }

    /// 注册流程内的首封信。发信失败会向上抛 503 `mail_unavailable`：账号已经建好，
    /// 用户可以用重发入口补——这里不把「没发出去」伪装成成功。
    void sendForNewAccount(UserAccount account) {
        String raw = this.tokens.issue(account.id(), AccountTokenPurpose.EMAIL_VERIFICATION,
                this.properties.getVerificationTokenTtl(), null);
        this.mailer.sendVerification(account.email(), raw);
    }

    /// 登录后重发验证信。超过窗口上限 → 429 `too_many_requests`。
    public void resend(String email) {
        String normalized = Emails.normalize(email);
        UserAccount account = this.users.findByNormalizedEmail(normalized).orElse(null);
        if (account == null || account.emailVerified()) {
            // 不给未注册 / 已验证的地址任何反馈：重发入口不充当账号枚举器。
            return;
        }
        if (!this.properties.isEmailVerificationRequired()) {
            throw ApiException.conflict("email verification is not required");
        }
        sendVerification(account);
    }

    /// 持邮件链接确认。令牌只能用一次，过期或用过都按同一个 400 处理。
    public void verify(String rawToken) {
        AccountToken token = this.tokens.consume(rawToken, AccountTokenPurpose.EMAIL_VERIFICATION);
        this.users.markEmailVerified(token.userId(), this.clock.instant());
    }

    private void sendVerification(UserAccount account) {
        Instant since = this.clock.instant().minus(this.properties.getVerificationResendWindow());
        int limit = this.properties.getVerificationResendLimit();
        if (limit > 0 && this.tokens.issuedSince(account.id(), AccountTokenPurpose.EMAIL_VERIFICATION, since) >= limit) {
            throw ApiException.tooManyRequests("verification mail resend limit reached; try again later");
        }
        String raw = this.tokens.issue(account.id(), AccountTokenPurpose.EMAIL_VERIFICATION,
                this.properties.getVerificationTokenTtl(), null);
        this.mailer.sendVerification(account.email(), raw);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}