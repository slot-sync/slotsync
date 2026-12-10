package top.bcw2.slotsync.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/// 懒扫描补算（policy-spec-v1.md §2）。
///
/// 策略的 `window` 短于全局 cron 周期时，写路径顺带对该 cid 做一次扫描，不必等 cron；
/// `window` 不短于 cron 周期时直接用 cron 结果。同一 (user, cid) 每个 window 最多补算一次，
/// 避免每次写入都全量扫码。
///
/// 扫描失败只记日志、不影响写入（数据面可用性优先，cron 仍会兜底）。
@Service
public class LazyRetentionScanner {

    private static final Logger log = LoggerFactory.getLogger(LazyRetentionScanner.class);

    private final CidPolicySource policySource;
    private final PolicySpecV1 policyParser;
    private final RetentionEngine engine;
    private final long cronPeriodMs;
    private final Map<String, Instant> lastScan = new ConcurrentHashMap<>();

    public LazyRetentionScanner(CidPolicySource policySource, PolicySpecV1 policyParser, RetentionEngine engine,
            @Value("${slotsync.gc.retention-interval-ms:3600000}") long cronPeriodMs) {
        this.policySource = policySource;
        this.policyParser = policyParser;
        this.engine = engine;
        this.cronPeriodMs = cronPeriodMs;
    }

    /// 若该 cid 的 window 短于 cron 周期，按 window 节流补算一次。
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
        String key = userId + "\u0000" + cid;
        Instant last = this.lastScan.get(key);
        if (last != null && now.toEpochMilli() - last.toEpochMilli() < windowMs) {
            return; // 一个 window 内只补算一次
        }
        this.lastScan.put(key, now);
        try {
            this.engine.scanCid(userId, cid, policy, now);
        } catch (RuntimeException ex) {
            log.warn("lazy retention scan failed for user={} cid={}: {}", userId, cid, ex.toString());
        }
    }
}
