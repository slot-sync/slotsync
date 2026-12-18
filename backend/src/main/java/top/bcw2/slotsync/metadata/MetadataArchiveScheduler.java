package top.bcw2.slotsync.metadata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/// 元数据归档的后台驱动：5 秒采样 + 定时/启动时归档已完成月份。
///
/// `slotsync.metadata-archive.enabled=false` 时整个调度器不注册；[MetadataArchiveService] 仍可用于查询。
/// 所有异常在这里吞掉并记录：归档失败不能拖垮数据面，下一轮继续重试。
@Component
@ConditionalOnProperty(prefix = "slotsync.metadata-archive", name = "enabled", havingValue = "true", matchIfMissing = true)
public class MetadataArchiveScheduler {

    private static final Logger log = LoggerFactory.getLogger(MetadataArchiveScheduler.class);

    private final MetadataArchiveService archive;

    public MetadataArchiveScheduler(MetadataArchiveService archive) {
        this.archive = archive;
    }

    /// 每 5 秒（默认）保存一次元数据快照。
    @Scheduled(
            fixedDelayString = "${slotsync.metadata-archive.interval-ms:5000}",
            initialDelayString = "${slotsync.metadata-archive.initial-delay-ms:5000}")
    public void sample() {
        try {
            archive.sample();
        } catch (RuntimeException ex) {
            log.warn("metadata archive: sample failed: {}", ex.toString());
        }
    }

    /// 应用启动并完成初始化后先扫一遍：补齐应用停机期间跨过的月份。
    @EventListener(ApplicationReadyEvent.class)
    public void finalizeOnStartup() {
        finalizeCompletedMonths();
    }

    /// 定时归档已完成月份；默认每小时扫一次（即使采样按月边界已经触发过，这里也能兜底重试失败）。
    @Scheduled(
            fixedDelayString = "${slotsync.metadata-archive.finalize-interval-ms:3600000}",
            initialDelayString = "${slotsync.metadata-archive.finalize-initial-delay-ms:60000}")
    public void finalizeCompletedMonths() {
        try {
            int finalized = archive.finalizeCompletedMonths();
            if (finalized > 0) {
                log.info("metadata archive: finalized {} completed month(s)", finalized);
            }
        } catch (RuntimeException ex) {
            log.warn("metadata archive: finalize scan failed: {}", ex.toString());
        }
    }
}
