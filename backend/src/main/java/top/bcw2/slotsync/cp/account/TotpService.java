package top.bcw2.slotsync.cp.account;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
// import java.time.Instant;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.security.PasskeyProperties;

/// 两步验证（TOTP）的登记、激活、停用与校验。
///
/// 这是「丢失认证器后的恢复通道」的一半：passkey 单独就能登录，丢了 passkey
/// 用密码 + 本类的动态码回到账号里，再重新登记 passkey。因此 TOTP 是密码的
/// 附属因子，而不是 passkey 的附属因子。
///
/// 登记是两步：`enroll` 生成密钥并给出 otpauth URI（此时账号仍只用密码登录），
/// `activate` 要用户回填一次动态码，证明认证器真的配好了——否则一个配错的手机会
/// 把账号锁死。
@Service
public class TotpService {

    private final UserRepository users;

    private final PasswordEncoder passwordEncoder;

    private final PasskeyProperties passkeyProperties;

    private Clock clock = Clock.systemUTC();

    public TotpService(UserRepository users, PasswordEncoder passwordEncoder, PasskeyProperties passkeyProperties) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.passkeyProperties = passkeyProperties;
    }

    /// 生成新密钥（覆盖未激活的旧登记）并返回给用户录入认证器。
    public Enrollment enroll(String userId) {
        UserAccount account = this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        String secret = TotpGenerator.newSecret();
        this.users.updateTotp(userId, secret, null);
        return new Enrollment(secret, otpauthUri(account.email(), secret));
    }

    /// 用一次动态码确认登记生效。
    public void activate(String userId, String code) {
        UserAccount account = this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        String secret = account.totp().secret();
        if (secret == null) {
            throw ApiException.conflict("start two-factor enrollment first");
        }
        if (!TotpGenerator.verify(secret, code, this.clock.instant())) {
            throw ApiException.invalid("invalid two-factor code");
        }
        this.users.updateTotp(userId, secret, this.clock.instant());
    }

    /// 停用两步验证：要求当前密码，避免会话被劫持后直接拆掉第二因子。
    public void disable(String userId, String password) {
        UserAccount account = this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        if (password == null || !this.passwordEncoder.matches(password, account.passwordHash())) {
            throw ApiException.forbidden("password is incorrect");
        }
        this.users.updateTotp(userId, null, null);
    }

    public boolean verify(String secret, String code) {
        return secret != null && TotpGenerator.verify(secret, code, this.clock.instant());
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    private String otpauthUri(String email, String secret) {
        String label = url(this.passkeyProperties.getRpName() + ":" + email);
        return "otpauth://totp/" + label
                + "?secret=" + secret
                + "&issuer=" + url(this.passkeyProperties.getRpName())
                + "&algorithm=SHA1&digits=6&period=30";
    }

    private static String url(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /// 登记结果：`secret` 供手动录入，`otpauth_uri` 供二维码/链接。
    public record Enrollment(String secret, String otpauth_uri) {
    }
}