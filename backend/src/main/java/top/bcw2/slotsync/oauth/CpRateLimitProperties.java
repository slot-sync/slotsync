package top.bcw2.slotsync.oauth;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.cp.rate-limit.*`：控制面 `/cp/v1/**` 独立的 user 维度限流预算（issue #48）。
///
/// 与数据面 `slotsync.rate-limit.*` 分桶：两套预算互不消耗，cp 的请求再密也不会
/// 挤占数据面的列表对账额度，反之亦然。默认给 WebUI 的页面切换 / 轮询留更宽的余量。
@ConfigurationProperties(prefix = "slotsync.cp.rate-limit")
public class CpRateLimitProperties {

    /// 桶容量 / 每窗口补充量（默认 240 次）。
    private long capacity = 240;

    /// 补充窗口（默认 1 分钟，即 240 次/分钟）。
    private Duration refillPeriod = Duration.ofMinutes(1);

    /// 占位：管理员豁免尚未接入（保留与数据面口径一致）。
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
