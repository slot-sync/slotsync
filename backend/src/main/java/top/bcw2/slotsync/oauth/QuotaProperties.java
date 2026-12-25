package top.bcw2.slotsync.oauth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.quota.*`：配额上限的 yaml 默认值（issue #36 起可被管理员面板的运行时设置覆盖）。
///
/// 已用量是数据面派生值（从 `slot_version` 的未回收字节实时汇总，可全量重算）。
/// 生效上限由 {@link QuotaLimits} 给出：实例设置 > yaml 默认，再叠加按用户 / 按 cid 的覆盖。
@ConfigurationProperties(prefix = "slotsync.quota")
public class QuotaProperties {

    /// 单对象（单 slot 写入）字节上限，超限 `413`。默认 1 MiB。
    private long maxObjectBytes = 1024L * 1024;

    /// 用户总字节配额，超限 `507`。默认 64 MiB。
    private long maxUserBytes = 64L * 1024 * 1024;

    /// 单个 cid 的字节配额，超限 `507`。默认 64 MiB。
    private long maxCidBytes = 64L * 1024 * 1024;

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

    public long getMaxCidBytes() {
        return maxCidBytes;
    }

    public void setMaxCidBytes(long maxCidBytes) {
        this.maxCidBytes = maxCidBytes;
    }

    public boolean isExemptAdmin() {
        return exemptAdmin;
    }

    public void setExemptAdmin(boolean exemptAdmin) {
        this.exemptAdmin = exemptAdmin;
    }
}
