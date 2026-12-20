package top.bcw2.slotsync.metadata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/// 元数据归档的后台驱动：启动自检、月度归档、保留期/配额清理。
///
/// 归档数据由 GC 删除路径同步写入，不再有周期性的全量采样任务。
/// 默认关闭（`slotsync.metadata-archive.enabled=false`）；启用时启动阶段校验 7z，
/// 缺失会快速失败，而不是等到第一次月度归档才发现。
@Component
@ConditionalOnProperty(prefix = "slotsync.metadata-archive", name = "enabled", havingValue = "true")
public class MetadataArchiveScheduler {

    private static final Logger log = LoggerFactory.getLogger(MetadataArchiveScheduler.class);

    private final MetadataArchiveService archive;

    public MetadataArchiveScheduler(MetadataArchiveService archive) {
        this.archive = archive;
    }

    /// 启动自检 + 补齐应用停机期间跨过的月份 + 清理过期归档。
    @EventListener(ApplicationReadyEvent.class)
    public void finalizeOnStartup() {
        archive.verifyReady();
        finalizeCompletedMonths();
        prune();
    }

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

    @Scheduled(
            fixedDelayString = "${slotsync.metadata-archive.prune-interval-ms:3600000}",
            initialDelayString = "${slotsync.metadata-archive.prune-initial-delay-ms:120000}")
    public void prune() {
        try {
            int deleted = archive.prune();
            if (deleted > 0) {
                log.info("metadata archive: pruned {} expired/quota archive file(s)", deleted);
            }
        } catch (RuntimeException ex) {
            log.warn("metadata archive: prune failed: {}", ex.toString());
        }
    }
}
