package top.bcw2.slotsync.cp.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.security.*`：p2 安全套件的策略开关与阈值。
///
/// 这里的数字都是需求项（令牌有效期、重发上限、重试上限、锁定时长），文档
/// `control-plane-v1.md` §1/§2、`backend-design.md` §4 引用的是「有限制」这个事实，
/// 具体取值在配置里，部署方可按自己的风险模型调整。
@ConfigurationProperties(prefix = "slotsync.security")
public class AuthHardeningProperties {

    /// 是否要求邮箱验证。false：注册即 active（p1 行为）；true：注册后 pending，
    /// 直到点开验证链接。既有账号永远是已验证（迁移默认值），不追溯。
    private boolean emailVerificationRequired = false;

    /// 验证链接有效期。
    private Duration verificationTokenTtl = Duration.ofHours(24);

    /// 同一账号在窗口内最多能请求几次验证信。
    private int verificationResendLimit = 3;

    /// 验证信重发窗口。
    private Duration verificationResendWindow = Duration.ofHours(1);

    /// 自助重置链接有效期。
    private Duration resetTokenTtl = Duration.ofHours(1);

    /// 同一账号在窗口内最多能请求几次重置信。
    private int resetResendLimit = 3;

    /// 重置信重发窗口。
    private Duration resetResendWindow = Duration.ofHours(1);

    /// 单 IP 在窗口内允许的认证失败次数（超过 → 423 login_locked）。
    private int ipMaxAttempts = 20;

    /// 单 IP 失败计数窗口。
    private Duration ipWindow = Duration.ofMinutes(15);

    /// 单账号连续失败多少次后锁定。
    private int accountMaxFailures = 5;

    /// 锁定时长（自动释放的时长；关闭自动释放时它只用于展示「已锁定」）。
    private Duration lockoutDuration = Duration.ofMinutes(15);

    /// 锁定期满是否自动释放。关掉即「锁定直到运维手工解锁」。
    private boolean lockoutAutoRelease = true;

    /// WebUI 的公开基址：邮件里的验证/重置链接指到这里（由前端路由承接）。
    private String webuiBaseUrl = "http://127.0.0.1:5173";

    /// 运维解锁用的共享令牌；空串 = 管理端点关闭（404）。
    private String operatorToken = "";

    /// 反代转发的客户端 IP 头；只有在 {@link #isTrustClientIpHeader()} 打开时才采信。
    private String clientIpHeader = "X-Forwarded-For";

    /// 是否采信 {@link #getClientIpHeader()}。直连部署必须保持 false，
    /// 否则客户端可以自己伪造 IP 绕过按 IP 的最大重试。
    private boolean trustClientIpHeader = false;

    public boolean isEmailVerificationRequired() {
        return emailVerificationRequired;
    }

    public void setEmailVerificationRequired(boolean emailVerificationRequired) {
        this.emailVerificationRequired = emailVerificationRequired;
    }

    public Duration getVerificationTokenTtl() {
        return verificationTokenTtl;
    }

    public void setVerificationTokenTtl(Duration verificationTokenTtl) {
        this.verificationTokenTtl = verificationTokenTtl;
    }

    public int getVerificationResendLimit() {
        return verificationResendLimit;
    }

    public void setVerificationResendLimit(int verificationResendLimit) {
        this.verificationResendLimit = verificationResendLimit;
    }

    public Duration getVerificationResendWindow() {
        return verificationResendWindow;
    }

    public void setVerificationResendWindow(Duration verificationResendWindow) {
        this.verificationResendWindow = verificationResendWindow;
    }

    public Duration getResetTokenTtl() {
        return resetTokenTtl;
    }

    public void setResetTokenTtl(Duration resetTokenTtl) {
        this.resetTokenTtl = resetTokenTtl;
    }

    public int getResetResendLimit() {
        return resetResendLimit;
    }

    public void setResetResendLimit(int resetResendLimit) {
        this.resetResendLimit = resetResendLimit;
    }

    public Duration getResetResendWindow() {
        return resetResendWindow;
    }

    public void setResetResendWindow(Duration resetResendWindow) {
        this.resetResendWindow = resetResendWindow;
    }

    public int getIpMaxAttempts() {
        return ipMaxAttempts;
    }

    public void setIpMaxAttempts(int ipMaxAttempts) {
        this.ipMaxAttempts = ipMaxAttempts;
    }

    public Duration getIpWindow() {
        return ipWindow;
    }

    public void setIpWindow(Duration ipWindow) {
        this.ipWindow = ipWindow;
    }

    public int getAccountMaxFailures() {
        return accountMaxFailures;
    }

    public void setAccountMaxFailures(int accountMaxFailures) {
        this.accountMaxFailures = accountMaxFailures;
    }

    public Duration getLockoutDuration() {
        return lockoutDuration;
    }

    public void setLockoutDuration(Duration lockoutDuration) {
        this.lockoutDuration = lockoutDuration;
    }

    public boolean isLockoutAutoRelease() {
        return lockoutAutoRelease;
    }

    public void setLockoutAutoRelease(boolean lockoutAutoRelease) {
        this.lockoutAutoRelease = lockoutAutoRelease;
    }

    public String getWebuiBaseUrl() {
        return webuiBaseUrl;
    }

    public void setWebuiBaseUrl(String webuiBaseUrl) {
        this.webuiBaseUrl = webuiBaseUrl;
    }

    public String getOperatorToken() {
        return operatorToken;
    }

    public void setOperatorToken(String operatorToken) {
        this.operatorToken = operatorToken;
    }

    public String getClientIpHeader() {
        return clientIpHeader;
    }

    public void setClientIpHeader(String clientIpHeader) {
        this.clientIpHeader = clientIpHeader;
    }

    public boolean isTrustClientIpHeader() {
        return trustClientIpHeader;
    }

    public void setTrustClientIpHeader(boolean trustClientIpHeader) {
        this.trustClientIpHeader = trustClientIpHeader;
    }
}
