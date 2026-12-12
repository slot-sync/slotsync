package top.bcw2.slotsync.cp.security;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Component;

/// 按来源 IP 的最大重试（backend-design.md §4 的「匿名爆破面」的唯一落点）。
///
/// 只统计认证尝试（登录端点），窗口内的失败次数达到上限就拒绝整个来源的登录请求。
/// 数据落在 cp 的 auth_attempt 表，而不是进程内 Map：单实例部署下两者等价，但多实例
/// 或重启后前者仍然正确，且不需要额外的集中式限流器。
@Component
public class IpAttemptLimiter {

    private final LoginAttemptRepository attempts;

    private final AuthHardeningProperties properties;

    private Clock clock = Clock.systemUTC();

    public IpAttemptLimiter(LoginAttemptRepository attempts, AuthHardeningProperties properties) {
        this.attempts = attempts;
        this.properties = properties;
    }

    /// 该来源当前是否已被限流。
    public boolean isBlocked(String clientIp) {
        if (!enabled() || clientIp == null || clientIp.isBlank()) {
            return false;
        }
        Instant windowStart = this.clock.instant().minus(this.properties.getIpWindow());
        return this.attempts.countSince(subject(clientIp), windowStart) >= this.properties.getIpMaxAttempts();
    }

    /// 记一次认证失败（401）到该来源。
    public void recordFailure(String clientIp) {
        if (!enabled() || clientIp == null || clientIp.isBlank()) {
            return;
        }
        Instant now = this.clock.instant();
        this.attempts.record(subject(clientIp), now, now.minus(this.properties.getIpWindow()));
    }

    private boolean enabled() {
        return this.properties.getIpMaxAttempts() > 0;
    }

    private static String subject(String clientIp) {
        return "ip:" + clientIp;
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}