package top.bcw2.slotsync.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/// 懒扫描补算（policy-spec-v1.md §2 / issue #14）。
///
/// 数据面**读**（get/list）在服务前检查规则：该 cid 的 `window` 短于 cron 周期、且已 due
/// （距上次扫描 ≥ window）时补算一轮，否则直接用 cron 结果。**写不触发**。
///
/// 并发门控（running/dirty）与 `last_scanned_at` 持久化都在 [RetentionScanCoordinator]；
/// cron 与懒扫描共用同一套状态与时钟，因此不会重叠，重启也不会重置。
@Service
public class LazyRetentionScanner {

    private final CidPolicySource policySource;
    private final PolicySpecV1 policyParser;
    private final RetentionScanCoordinator coordinator;
    private final RetentionScanStateStore scanState;
    private final long cronPeriodMs;

    public LazyRetentionScanner(CidPolicySource policySource, PolicySpecV1 policyParser,
            RetentionScanCoordinator coordinator, RetentionScanStateStore scanState,
            @Value("${slotsync.gc.retention-interval-ms:3600000}") long cronPeriodMs) {
        this.policySource = policySource;
        this.policyParser = policyParser;
        this.coordinator = coordinator;
        this.scanState = scanState;
        this.cronPeriodMs = cronPeriodMs;
    }

    /// 数据面读路径调用：只在 window 短于 cron 周期且已 due 时补算一轮。
    public void maybeScan(String userId, String cid) {
        Optional<String> json = this.policySource.policyJson(userId, cid);
        if (json.isEmpty()) {
            return;
        }
        CidPolicy policy;
        try {
            policy = this.policyParser.parse(json.get());
        } catch (RuntimeException ex) {
            return; // 策略非法：留给 cron 的告警路径
        }
        Instant now = Instant.now();
        long windowMs = Duration.between(policy.retention().window().cutoff(now), now).toMillis();
        if (windowMs >= this.cronPeriodMs) {
            return; // window 不短于 cron：直接用 cron 结果
        }
        Instant last = this.scanState.lastScannedAt(userId, cid).orElse(null);
        if (last != null && now.toEpochMilli() - last.toEpochMilli() < windowMs) {
            return; // 未 due
        }
        this.coordinator.scanCid(userId, cid, policy, now);
    }
}
