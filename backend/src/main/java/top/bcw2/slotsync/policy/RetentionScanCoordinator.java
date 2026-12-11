package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/// 保留扫描的执行点：cron 与懒扫描共用同一套 per-cid 并发门控（CAS 的 running/dirty）。
///
/// - `running`：同一 cid 同时只允许一个扫描在跑（cron 与懒扫描不会重叠）；`running` 即节流，
///   没有基于时间的重放间隔。
/// - `dirty`：扫描在跑时又发现该 cid 需要再扫（懒扫描判定 due），标记一次；当前一轮结束后
///   清 dirty 并立刻再跑一轮，于是重复到达坍缩成**一次**后续，而不是每次读都扫。
///
/// 扫描失败只记日志、不向外抛（读路径不应因保留扫描失败而失败；cron 下轮兜底）。
/// `last_scanned_at` 持久化在 [RetentionScanStateStore]，cron 与懒扫描写同一个字段。
@Service
public class RetentionScanCoordinator {

    private static final Logger log = LoggerFactory.getLogger(RetentionScanCoordinator.class);

    private final RetentionEngine engine;
    private final RetentionScanStateStore scanState;
    private final Map<String, Flags> flags = new ConcurrentHashMap<>();

    public RetentionScanCoordinator(RetentionEngine engine, RetentionScanStateStore scanState) {
        this.engine = engine;
        this.scanState = scanState;
    }

    /// 扫描一个 cid：CAS `running`；成功后更新持久化的 `last_scanned_at`；消费 `dirty` 再跑一轮。
    public void scanCid(String userId, String cid, CidPolicy policy, Instant now) {
        Flags f = this.flags.computeIfAbsent(userId + "\u0000" + cid, k -> new Flags());
        if (!f.running.compareAndSet(false, true)) {
            // 已有扫描在跑：标记一次后续（重复到达坍缩成一次）。
            f.dirty.set(true);
            return;
        }
        try {
            do {
                f.dirty.set(false);
                try {
                    this.engine.scanCid(userId, cid, policy, now);
                } catch (RuntimeException ex) {
                    log.warn("retention scan failed for user={} cid={}: {}", userId, cid, ex.toString());
                }
                this.scanState.markScanned(userId, cid, Instant.now());
            } while (f.dirty.getAndSet(false));
        } finally {
            f.running.set(false);
        }
    }

    private static final class Flags {

        private final AtomicBoolean running = new AtomicBoolean();

        private final AtomicBoolean dirty = new AtomicBoolean();
    }
}
