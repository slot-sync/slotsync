package top.bcw2.slotsync.policy;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/// 保留策略的定时驱动（「稀疏化」阶段）：按 cid 读策略 → 对每个 slot 做 checkpoint 晋升 + 内容回收。
///
/// 与 liveness GC（gc.LivenessGc）构成两阶段 cron（package-info 约定）；本阶段只处理**存续** cid 的版本稀疏化，
/// 不负责已删除数据的物理回收。周期见 `slotsync.gc.retention-interval-ms`。
///
/// 扫描经 [RetentionScanCoordinator] 执行，与懒扫描共用 per-cid 的 running/dirty 门控与
/// 持久化的 `last_scanned_at`：两者不会对同一 cid 并发扫描。
@Service
public class RetentionScheduler {

    private static final Logger log = LoggerFactory.getLogger(RetentionScheduler.class);

    private final CidPolicySource policySource;
    private final PolicySpecV1 policyParser;
    private final RetentionScanCoordinator coordinator;

    public RetentionScheduler(CidPolicySource policySource, PolicySpecV1 policyParser,
            RetentionScanCoordinator coordinator) {
        this.policySource = policySource;
        this.policyParser = policyParser;
        this.coordinator = coordinator;
    }

    /// 定时驱动：一个周期跑一轮；异常吞掉，GC 挂掉不拖垮应用。
    @Scheduled(fixedDelayString = "${slotsync.gc.retention-interval-ms:3600000}",
            initialDelayString = "${slotsync.gc.retention-initial-delay-ms:120000}")
    public void scheduledScan() {
        try {
            ScanReport report = scanOnce();
            if (report.scanned() > 0 || report.skipped() > 0) {
                log.info("retention gc: scanned cids={} skipped={}", report.scanned(), report.skipped());
            }
        } catch (RuntimeException ex) {
            log.warn("retention gc round failed: {}", ex.toString());
        }
    }

    /// 扫描一轮：逐个 cid 解析策略并执行；单个 cid 失败不挡其他 cid。
    public ScanReport scanOnce() {
        int scanned = 0;
        int skipped = 0;
        Instant now = Instant.now();
        for (CidPolicyEntry entry : this.policySource.all()) {
            try {
                CidPolicy policy = this.policyParser.parse(entry.policyJson());
                this.coordinator.scanCid(entry.userId(), entry.cid(), policy, now);
                scanned++;
            } catch (RuntimeException ex) {
                log.warn("retention gc: skip user={} cid={}: {}", entry.userId(), entry.cid(), ex.toString());
                skipped++;
            }
        }
        return new ScanReport(scanned, skipped);
    }

    /// 一轮扫描结果。
    public record ScanReport(int scanned, int skipped) {
    }
}
