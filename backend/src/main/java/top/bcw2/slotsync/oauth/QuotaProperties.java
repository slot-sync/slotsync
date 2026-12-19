package top.bcw2.slotsync.oauth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.quota.*`：p1 配额上限（yaml 写死；cid 细分 / 管理员改限属后续 phase）。
///
/// 已用量是数据面派生值（可全量重算），数据面落地前由 {@link UserByteUsage} 的 0 实现兜底；
/// 管理员的「全量校准配额」API 仅覆盖缓存/计数漂移，不改上限本身。
@ConfigurationProperties(prefix = "slotsync.quota")
public class QuotaProperties {

    /// 单对象（单 slot 写入）字节上限，超限 `413`。默认 1 MiB。
    private long maxObjectBytes = 1024L * 1024;

    /// 用户总字节配额，超限 `507`。默认 64 MiB。
    private long maxUserBytes = 64L * 1024 * 1024;

    /// 管理员是否豁免配额限制（尚未接入 QuotaFilter）。
    private boolean exemptAdmin = false;

    public long getMaxObjectBytes() {
        return maxObjectBytes;
    }

    public void setMaxObjectBytes(long maxObjectBytes) {
        this.maxObjectBytes = maxObjectBytes;
    }

    public long getMaxUserBytes() {
        return maxUserBytes;
    }

    public void setMaxUserBytes(long maxUserBytes) {
        this.maxUserBytes = maxUserBytes;
    }

    public boolean isExemptAdmin() {
        return exemptAdmin;
    }

    public void setExemptAdmin(boolean exemptAdmin) {
        this.exemptAdmin = exemptAdmin;
    }
}