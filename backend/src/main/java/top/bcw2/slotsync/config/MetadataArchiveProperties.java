package top.bcw2.slotsync.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.metadata-archive.*`：GC 删除的 slot 元数据归档（热日志 + 7z 冷归档）参数。
///
/// 时间边界一律使用 UTC：日文件是 `hot/YYYY-MM/YYYY-MM-DD.bin`，月归档是 `cold/YYYY-MM.7z`。
@ConfigurationProperties(prefix = "slotsync.metadata-archive")
public class MetadataArchiveProperties {

    /// 是否启用月度归档、清理与启动自检后台任务。默认关闭，避免相对目录和外部 7z 依赖意外生效。
    private boolean enabled = false;

    /// 已完成月份归档扫描周期（毫秒）。
    private long finalizeIntervalMs = 3_600_000L;

    /// 首次已完成月份归档扫描延迟（毫秒）。
    private long finalizeInitialDelayMs = 60_000L;

    /// 过期/配额清理扫描周期（毫秒）。
    private long pruneIntervalMs = 3_600_000L;

    /// 首次清理扫描延迟（毫秒）。
    private long pruneInitialDelayMs = 120_000L;

    /// 归档根目录；其下是 `hot/`、`cold/`、`work/`、`cache/`。
    private String directory = "./metadata-archive";

    /// 归档保留天数；<= 0 表示不按时间清理。
    private int retentionDays = 90;

    /// 归档总字节上限；<= 0 表示不限制。超限时优先删除最旧的冷归档。
    private long maxBytes = 0L;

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

    public long getPruneIntervalMs() {
        return pruneIntervalMs;
    }

    public void setPruneIntervalMs(long pruneIntervalMs) {
        this.pruneIntervalMs = pruneIntervalMs;
    }

    public long getPruneInitialDelayMs() {
        return pruneInitialDelayMs;
    }

    public void setPruneInitialDelayMs(long pruneInitialDelayMs) {
        this.pruneInitialDelayMs = pruneInitialDelayMs;
    }

    public String getDirectory() {
        return directory;
    }

    public void setDirectory(String directory) {
        this.directory = directory;
    }

    public int getRetentionDays() {
        return retentionDays;
    }

    public void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    public void setMaxBytes(long maxBytes) {
        this.maxBytes = maxBytes;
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
