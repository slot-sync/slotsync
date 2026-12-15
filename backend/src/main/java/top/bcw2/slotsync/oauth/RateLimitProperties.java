package top.bcw2.slotsync.oauth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.rate-limit.*`：user 维度限流预算（Bucket4j 单 filter 实现）。
///
/// 预算为「用户级」而不下发给客户端；取值应相对宽裕，给列表对账轮询留额度，
/// 客户端按自己的配置自律匹配。匿名维度不做（必须登录），爆破面留给 p2 安全套件。
@ConfigurationProperties(prefix = "slotsync.rate-limit")
public class RateLimitProperties {

    /// 桶容量 / 每窗口补充量（默认 120 次）。
    private long capacity = 120;

    /// 补充窗口（默认 1 分钟，即 120 次/分钟）。
    private Duration refillPeriod = Duration.ofMinutes(1);

    /// 管理员是否豁免限流桶（尚未接入 RateLimitFilter）
    private boolean exemptAdmin = false;

    public long getCapacity() {
        return capacity;
    }

    public void setCapacity(long capacity) {
        this.capacity = capacity;
    }

    public Duration getRefillPeriod() {
        return refillPeriod;
    }

    public void setRefillPeriod(Duration refillPeriod) {
        this.refillPeriod = refillPeriod;
    }

    public boolean isExemptAdmin() {
        return exemptAdmin;
    }

    public void setExemptAdmin(boolean exemptAdmin) {
        this.exemptAdmin = exemptAdmin;
    }
}