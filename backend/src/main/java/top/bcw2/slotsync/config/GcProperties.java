package top.bcw2.slotsync.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.gc.*`：数据面 GC 与保留策略扫描的周期参数。
@ConfigurationProperties(prefix = "slotsync.gc")
public class GcProperties {

    /// 数据面 liveness GC 周期（毫秒）。
    private long livenessIntervalMs = 600_000L;

    /// 数据面 liveness GC 首次延迟（毫秒）。
    private long livenessInitialDelayMs = 60_000L;

    /// 单轮最多回收的 retired incarnation 数（避免一轮 GC 长时间占锁）。
    private int livenessMaxIncarnationsPerRound = 1000;

    /// 保留策略稀疏化扫描周期（毫秒）。
    private long retentionIntervalMs = 3_600_000L;

    /// 保留策略稀疏化扫描首次延迟（毫秒）。
    private long retentionInitialDelayMs = 120_000L;

    public long getLivenessIntervalMs() {
        return livenessIntervalMs;
    }

    public void setLivenessIntervalMs(long livenessIntervalMs) {
        this.livenessIntervalMs = livenessIntervalMs;
    }

    public long getLivenessInitialDelayMs() {
        return livenessInitialDelayMs;
    }

    public void setLivenessInitialDelayMs(long livenessInitialDelayMs) {
        this.livenessInitialDelayMs = livenessInitialDelayMs;
    }

    public int getLivenessMaxIncarnationsPerRound() {
        return livenessMaxIncarnationsPerRound;
    }

    public void setLivenessMaxIncarnationsPerRound(int livenessMaxIncarnationsPerRound) {
        this.livenessMaxIncarnationsPerRound = livenessMaxIncarnationsPerRound;
    }

    public long getRetentionIntervalMs() {
        return retentionIntervalMs;
    }

    public void setRetentionIntervalMs(long retentionIntervalMs) {
        this.retentionIntervalMs = retentionIntervalMs;
    }

    public long getRetentionInitialDelayMs() {
        return retentionInitialDelayMs;
    }

    public void setRetentionInitialDelayMs(long retentionInitialDelayMs) {
        this.retentionInitialDelayMs = retentionInitialDelayMs;
    }
}
