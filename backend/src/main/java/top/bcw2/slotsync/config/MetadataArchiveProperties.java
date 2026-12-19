package top.bcw2.slotsync.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.metadata-archive.*`：数据面 slot 元数据快照（冷数据归档）的采样与归档参数。
///
/// 采样边界一律使用 UTC：日文件是 `hot/YYYY-MM/YYYY-MM-DD.bin`，月归档是 `cold/YYYY-MM.7z`。
@ConfigurationProperties(prefix = "slotsync.metadata-archive")
public class MetadataArchiveProperties {

    /// 是否启用 5 秒采样与月度归档的后台任务。
    private boolean enabled = true;

    /// 元数据采样周期（毫秒）。
    private long intervalMs = 5_000L;

    /// 首次采样延迟（毫秒）。
    private long initialDelayMs = 5_000L;

    /// 已完成月份归档扫描周期（毫秒）。
    private long finalizeIntervalMs = 3_600_000L;

    /// 首次已完成月份归档扫描延迟（毫秒）。
    private long finalizeInitialDelayMs = 60_000L;

    /// 归档根目录；其下是 `hot/`、`cold/`、`work/`、`cache/`。
    private String directory = "./metadata-archive";

    /// 冷归档解压后保留在 `cache/` 中的最近月份数（至少按 1 处理）。
    private int coldCacheMonths = 2;

    /// 7z 可执行文件；留空时自动探测 PATH 与常见安装位置。
    private String sevenZipCommand = "";

    /// 7z 压缩级别（`-mx`，0 或 1-9）。
    private int sevenZipLevel = 5;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getIntervalMs() {
        return intervalMs;
    }

    public void setIntervalMs(long intervalMs) {
        this.intervalMs = intervalMs;
    }

    public long getInitialDelayMs() {
        return initialDelayMs;
    }

    public void setInitialDelayMs(long initialDelayMs) {
        this.initialDelayMs = initialDelayMs;
    }

    public long getFinalizeIntervalMs() {
        return finalizeIntervalMs;
    }

    public void setFinalizeIntervalMs(long finalizeIntervalMs) {
        this.finalizeIntervalMs = finalizeIntervalMs;
    }

    public long getFinalizeInitialDelayMs() {
        return finalizeInitialDelayMs;
    }

    public void setFinalizeInitialDelayMs(long finalizeInitialDelayMs) {
        this.finalizeInitialDelayMs = finalizeInitialDelayMs;
    }

    public String getDirectory() {
        return directory;
    }

    public void setDirectory(String directory) {
        this.directory = directory;
    }

    public int getColdCacheMonths() {
        return coldCacheMonths;
    }

    public void setColdCacheMonths(int coldCacheMonths) {
        this.coldCacheMonths = coldCacheMonths;
    }

    public String getSevenZipCommand() {
        return sevenZipCommand;
    }

    public void setSevenZipCommand(String sevenZipCommand) {
        this.sevenZipCommand = sevenZipCommand;
    }

    public int getSevenZipLevel() {
        return sevenZipLevel;
    }

    public void setSevenZipLevel(int sevenZipLevel) {
        this.sevenZipLevel = sevenZipLevel;
    }
}
