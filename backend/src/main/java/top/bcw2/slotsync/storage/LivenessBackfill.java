package top.bcw2.slotsync.storage;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/// 启动回填（issue #12）：把控制面的 cid 身份搬进数据面，并给存量 slot 建立 incarnation。
///
/// 幂等：每次启动都跑，已回填的行不会再变（`ON DUPLICATE KEY` + `incarnation_id IS NULL` 条件）。
/// 顺序在 Flyway 之后：V9 先拆掉旧主键，这里再补 `incarnation_id`；因此 V9 的列保持可空。
///
/// 孤儿（dp 有、cp 没有的 cid）按设计稿「启动即清理」直接删掉；已死的身份会在
/// `cid_liveness` 同步阶段被回收。不做静默残留，否则后面的外键/唯一约束会一直起不来。
@Component
public class LivenessBackfill implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LivenessBackfill.class);

    private final JdbcTemplate dp;
    private final JdbcTemplate cp;
    private final LivenessStore liveness;
    private final TransactionTemplate tx;

    public LivenessBackfill(@Qualifier("dpJdbcTemplate") JdbcTemplate dp,
            @Qualifier("cpJdbcTemplate") JdbcTemplate cp, LivenessStore liveness,
            @Qualifier("dpTransactionTemplate") TransactionTemplate dpTransactionTemplate) {
        this.dp = dp;
        this.cp = cp;
        this.liveness = liveness;
        this.tx = dpTransactionTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        int cids = backfillCids();
        int slots = backfillSlots();
        if (cids > 0 || slots > 0) {
            log.info("liveness backfill: cids={} slots={}", cids, slots);
        }
    }

    /// 控制面 `client_namespace` → 数据面 `cid_liveness`。
    ///
    /// 同名 cid 删掉再注册会拿到新 cid_id；库里旧行（旧身份的数据还在等 GC）必须先回收，
    /// 否则改 `cid_liveness.cid_id` 会被 `slot_incarnation` 的外键拒绝。控制面是权威。
    private int backfillCids() {
        List<Map<String, Object>> rows = this.cp.queryForList(
                "SELECT user_id, cid, cid_id FROM client_namespace");
        int count = 0;
        for (Map<String, Object> row : rows) {
            String userId = (String) row.get("user_id");
            String cid = (String) row.get("cid");
            String cidId = (String) row.get("cid_id");
            Instant now = Instant.now();
            this.tx.executeWithoutResult(status -> {
                Optional<String> stored = this.liveness.lockCid(userId, cid);
                if (stored.isEmpty()) {
                    this.liveness.lockOrCreateCid(userId, cid, cidId, now);
                } else if (!stored.get().equals(cidId)) {
                    // 旧身份已死：先清它的 incarnation/数据行，再换成新身份。
                    // 还没回填 incarnation 的旧数据行（V8 之前）属于旧身份，也一并清掉，
                    // 否则下一步 backfillSlots 会把它们挂到新身份上。
                    this.liveness.purgeIdentity(stored.get());
                    this.liveness.purgeUnbackfilledRows(userId, cid);
                    this.liveness.deleteCid(userId, cid);
                    this.liveness.lockOrCreateCid(userId, cid, cidId, now);
                } else {
                    this.liveness.markAlive(userId, cid);
                }
            });
            count++;
        }
        return count;
    }

    /// 存量 slot → incarnation，并把数据行的 `incarnation_id` 填上。
    private int backfillSlots() {
        List<Map<String, Object>> slots = this.dp.queryForList(
                "SELECT DISTINCT user_id, cid, sid FROM slot WHERE incarnation_id IS NULL");
        int count = 0;
        for (Map<String, Object> slot : slots) {
            String userId = (String) slot.get("user_id");
            String cid = (String) slot.get("cid");
            String sid = (String) slot.get("sid");
            boolean[] filled = { false };
            this.tx.executeWithoutResult(status -> {
                List<String> cidIds = this.dp.queryForList(
                        "SELECT cid_id FROM cid_liveness WHERE user_id = ? AND cid = ?",
                        String.class, userId, cid);
                if (cidIds.isEmpty()) {
                    // 孤儿（dp 有、cp 没有）：按设计稿的「启动即清理」直接清掉。
                    this.dp.update("DELETE FROM slot_heat WHERE user_id = ? AND cid = ? AND sid = ?",
                            userId, cid, sid);
                    this.dp.update("DELETE FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ?",
                            userId, cid, sid);
                    this.dp.update("DELETE FROM slot WHERE user_id = ? AND cid = ? AND sid = ?",
                            userId, cid, sid);
                    log.warn("liveness backfill: orphan slot purged: user={} cid={} sid={}", userId, cid, sid);
                    return;
                }
                long incarnationId = this.liveness.resolveOrCreateIncarnation(
                        cidIds.get(0), sid, Instant.now());
                this.dp.update("UPDATE slot SET incarnation_id = ? "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? AND incarnation_id IS NULL",
                        incarnationId, userId, cid, sid);
                this.dp.update("UPDATE slot_version SET incarnation_id = ? "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? AND incarnation_id IS NULL",
                        incarnationId, userId, cid, sid);
                this.dp.update("UPDATE slot_heat SET incarnation_id = ? "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? AND incarnation_id IS NULL",
                        incarnationId, userId, cid, sid);
                filled[0] = true;
            });
            if (filled[0]) {
                count++;
            }
        }
        return count;
    }
}
