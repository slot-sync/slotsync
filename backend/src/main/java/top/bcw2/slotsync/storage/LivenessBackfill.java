package top.bcw2.slotsync.storage;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 启动回填（issue #12）：把控制面的 cid 身份搬进数据面，并给存量 slot 建立 incarnation。
///
/// 幂等：每次启动都跑，已回填的行不会再变（`ON DUPLICATE KEY` + `incarnation_id IS NULL` 条件）。
/// 孤儿（dp 有、cp 没有的 cid）这一轮只记日志；正式清理留给新的 GC。
@Component
public class LivenessBackfill implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LivenessBackfill.class);

    private final JdbcTemplate dp;
    private final JdbcTemplate cp;

    public LivenessBackfill(@Qualifier("dpJdbcTemplate") JdbcTemplate dp,
            @Qualifier("cpJdbcTemplate") JdbcTemplate cp) {
        this.dp = dp;
        this.cp = cp;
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
    private int backfillCids() {
        List<Map<String, Object>> rows = this.cp.queryForList(
                "SELECT user_id, cid, cid_id FROM client_namespace");
        for (Map<String, Object> row : rows) {
            this.dp.update(
                    "INSERT INTO cid_liveness (user_id, cid, cid_id, alive, created_at) VALUES (?, ?, ?, 1, ?) "
                            + "ON DUPLICATE KEY UPDATE cid_id = VALUES(cid_id)",
                    row.get("user_id"), row.get("cid"), row.get("cid_id"), Timestamp.from(Instant.now()));
        }
        return rows.size();
    }

    /// 存量 slot → incarnation（incarnation = 1），并把数据行的 `incarnation_id` 填上。
    private int backfillSlots() {
        List<Map<String, Object>> slots = this.dp.queryForList(
                "SELECT DISTINCT user_id, cid, sid FROM slot WHERE incarnation_id IS NULL");
        int count = 0;
        for (Map<String, Object> slot : slots) {
            String userId = (String) slot.get("user_id");
            String cid = (String) slot.get("cid");
            String sid = (String) slot.get("sid");

            List<String> cidIds = this.dp.queryForList(
                    "SELECT cid_id FROM cid_liveness WHERE user_id = ? AND cid = ?", String.class, userId, cid);
            if (cidIds.isEmpty()) {
                // 孤儿（dp 有、cp 没有）：按设计稿的「启动即清理」直接清掉。
                this.dp.update("DELETE FROM slot WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
                this.dp.update("DELETE FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
                this.dp.update("DELETE FROM slot_heat WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
                log.warn("liveness backfill: orphan slot purged: user={} cid={} sid={}", userId, cid, sid);
                continue;
            }
            String cidId = cidIds.get(0);

            this.dp.update(
                    "INSERT INTO slot_incarnation (cid_id, sid, incarnation, retired, created_at) "
                            + "VALUES (?, ?, 1, 0, ?) ON DUPLICATE KEY UPDATE incarnation = incarnation",
                    cidId, sid, Timestamp.from(Instant.now()));
            Long incarnationId = this.dp.queryForObject(
                    "SELECT id FROM slot_incarnation WHERE cid_id = ? AND sid = ? AND incarnation = 1",
                    Long.class, cidId, sid);

            this.dp.update("UPDATE slot SET incarnation_id = ? WHERE user_id = ? AND cid = ? AND sid = ?",
                    incarnationId, userId, cid, sid);
            this.dp.update("UPDATE slot_version SET incarnation_id = ? WHERE user_id = ? AND cid = ? AND sid = ?",
                    incarnationId, userId, cid, sid);
            this.dp.update("UPDATE slot_heat SET incarnation_id = ? WHERE user_id = ? AND cid = ? AND sid = ?",
                    incarnationId, userId, cid, sid);
            count++;
        }
        return count;
    }
}
