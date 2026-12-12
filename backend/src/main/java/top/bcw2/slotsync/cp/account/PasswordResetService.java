package top.bcw2.slotsync.cp.account;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.security.AuthHardeningProperties;

/// 自服务密码重置：发信 + 持链接设置新密码。
///
/// 两条路径之一是这封邮件；另一条是运维直接改库（不经过本类）。
/// 请求入口对「地址不存在」与「发过信」返回同一个 202——密码重置页不该变成
/// 账号枚举器。验证码/上线后的一次性令牌生命周期见 `AuthHardeningProperties`。
@Service
public class PasswordResetService {

    private final UserRepository users;

    private final AccountTokens tokens;

    private final AccountMailer mailer;

    private final AccountService accounts;

    private final AuthHardeningProperties properties;

    private Clock clock = Clock.systemUTC();

    public PasswordResetService(UserRepository users, AccountTokens tokens, AccountMailer mailer,
            AccountService accounts, AuthHardeningProperties properties) {
        this.users = users;
        this.tokens = tokens;
        this.mailer = mailer;
        this.accounts = accounts;
        this.properties = properties;
    }

    /// 请求重置信。无论地址是否存在都「受理」（202），窗口内超限则静默不发，
    /// 避免把「这个地址有账号」或「刚发过」暴露给调用方。
    public void request(String email) {
        String normalized = Emails.normalize(email);
        UserAccount account = this.users.findByNormalizedEmail(normalized).orElse(null);
        if (account == null) {
            return;
        }
        Instant since = this.clock.instant().minus(this.properties.getResetResendWindow());
        int limit = this.properties.getResetResendLimit();
        if (limit > 0 && this.tokens.issuedSince(account.id(), AccountTokenPurpose.PASSWORD_RESET, since) >= limit) {
            return;
        }
        String raw = this.tokens.issue(account.id(), AccountTokenPurpose.PASSWORD_RESET,
                this.properties.getResetTokenTtl(), null);
        this.mailer.sendPasswordReset(account.email(), raw);
    }

    /// 持链接设置新密码：令牌一次性、会过期；设完即吊销全部授权与会话。
    public void confirm(String rawToken, String newPassword) {
        AccountToken token = this.tokens.consume(rawToken, AccountTokenPurpose.PASSWORD_RESET);
        this.accounts.resetPassword(token.userId(), newPassword);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}