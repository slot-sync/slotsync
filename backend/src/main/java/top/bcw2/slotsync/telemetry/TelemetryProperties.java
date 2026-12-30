package top.bcw2.slotsync.telemetry;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.telemetry.*`：存储侧容量序列的采集开关与周期（#19）。
///
/// 数据面探针（list/write/变更流）常开且开销可忽略；只有周期性聚合查询有开关，
/// 因为它要扫一遍版本表做 GROUP BY。
@ConfigurationProperties(prefix = "slotsync.telemetry")
public class TelemetryProperties {

    /// 存储容量序列采集周期（毫秒）：全库字节、用户数、每用户字节分布。
    private long storageScanIntervalMs = 300_000L;

    /// 首次采集延迟（毫秒）：避开启动期的 Flyway 迁移与缓存预热。
    private long storageScanInitialDelayMs = 60_000L;

    /// 是否采集存储容量序列；关闭后其余数据面探针不受影响。
    private boolean storageScanEnabled = true;

    public long getStorageScanIntervalMs() {
        return storageScanIntervalMs;
    }

    public void setStorageScanIntervalMs(long storageScanIntervalMs) {
        this.storageScanIntervalMs = storageScanIntervalMs;
    }

    public long getStorageScanInitialDelayMs() {
        return storageScanInitialDelayMs;
    }

    public void setStorageScanInitialDelayMs(long storageScanInitialDelayMs) {
        this.storageScanInitialDelayMs = storageScanInitialDelayMs;
    }

    public boolean isStorageScanEnabled() {
        return storageScanEnabled;
    }

    public void setStorageScanEnabled(boolean storageScanEnabled) {
        this.storageScanEnabled = storageScanEnabled;
    }
}
