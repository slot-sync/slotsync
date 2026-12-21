package top.bcw2.slotsync.storage;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/// 数据面 liveness / incarnation 的 SQL 收口（issue #12）。
///
/// 三张表的关系：
/// - `cid_liveness`：`(user_id, cid)` → `cid_id`（控制面分配的稳定身份）。写路径懒创建；
///   GC 枚举它，再按 `cid_id` 问控制面「还活着吗」。
/// - `slot_incarnation`：`(cid_id, sid)` 的每次生命周期。slot 删除只把当前行置 `retired=1`，
///   数据行保留给 GC；之后写路径会开一个新 incarnation。
/// - `slot` / `slot_version` / `slot_heat`：都带 `incarnation_id` 外键（RESTRICT）。
///
/// 并发序列化点：写/删/回收都先 `SELECT ... FOR UPDATE` 锁住 `cid_liveness` 那一行，
/// 于是同一 cid 下的「解析或新建 incarnation」「retire」「回收」天然串行。
/// 不同 cid 之间不互相阻塞。
///
/// 本类只做 SQL，不管事务边界：调用方（[JdbcSlotStorage]、[top.bcw2.slotsync.gc.LivenessGc]）
/// 用自己的 dp 事务包住这些方法。
public class LivenessStore {

    private final JdbcTemplate jdbc;

    public LivenessStore(JdbcTemplate dpJdbcTemplate) {
        this.jdbc = dpJdbcTemplate;
    }

    /// 锁住某个 `(user, cid)` 的 liveness 行（不存在返回 empty）。**必须在事务内调用。**
    public Optional<String> lockCid(String userId, String cid) {
        List<String> rows = this.jdbc.query(
                "SELECT cid_id FROM cid_liveness WHERE user_id = ? AND cid = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("cid_id"), userId, cid);
        return rows.stream().findFirst();
    }

    /// 按 cid_id 锁住 liveness 行（GC 用；cid_id 全局唯一）。
    public Optional<String> lockCidById(String cidId) {
        List<String> rows = this.jdbc.query(
                "SELECT cid_id FROM cid_liveness WHERE cid_id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getString("cid_id"), cidId);
        return rows.stream().findFirst();
    }

    /// 懒创建并用当前事务锁住 liveness 行，返回库里实际记录的 `cid_id`。
    ///
    /// `ON DUPLICATE KEY UPDATE` 不会覆盖已有的 `cid_id`：同名 cid 删掉再注册时，
    /// 旧行还在（等 GC），这里先拿到旧身份，由调用方判断是否过期。
    public String lockOrCreateCid(String userId, String cid, String cidId, Instant now) {
        this.jdbc.update(
                "INSERT INTO cid_liveness (user_id, cid, cid_id, alive, created_at) VALUES (?, ?, ?, 1, ?) "
                        + "ON DUPLICATE KEY UPDATE alive = 1",
                userId, cid, cidId, Timestamp.from(now));
        return lockCid(userId, cid).orElseThrow(() -> new IllegalStateException(
                "cid_liveness row vanished after insert for user=" + userId + " cid=" + cid));
    }

    /// 标记存活（写路径每次写都会刷新；GC 只看控制面，不依赖这一列）。
    public void markAlive(String userId, String cid) {
        this.jdbc.update("UPDATE cid_liveness SET alive = 1 WHERE user_id = ? AND cid = ?", userId, cid);
    }

    /// 删掉 liveness 行（必须先清掉引用它的 incarnation，否则外键 RESTRICT 会拒绝）。
    public void deleteCid(String userId, String cid) {
        this.jdbc.update("DELETE FROM cid_liveness WHERE user_id = ? AND cid = ?", userId, cid);
    }

    /// 解析 `(cid_id, sid)` 的当前 incarnation（retired=0）；不存在返回 empty。
    public Optional<Long> liveIncarnation(String cidId, String sid) {
        List<Long> rows = this.jdbc.queryForList(
                "SELECT id FROM slot_incarnation WHERE cid_id = ? AND sid = ? AND retired = 0 "
                        + "ORDER BY incarnation DESC LIMIT 1",
                Long.class, cidId, sid);
        return rows.stream().findFirst();
    }

    /// 同 [liveIncarnation]，但在事务内加行锁（写/删的序列化点）。
    public Optional<Long> lockLiveIncarnation(String cidId, String sid) {
        List<Long> rows = this.jdbc.queryForList(
                "SELECT id FROM slot_incarnation WHERE cid_id = ? AND sid = ? AND retired = 0 "
                        + "ORDER BY incarnation DESC LIMIT 1 FOR UPDATE",
                Long.class, cidId, sid);
        return rows.stream().findFirst();
    }

    /// 读路径解析：`(user, cid, sid)` 当前存续的 incarnation；已删除/从未写过返回 empty。
    ///
    /// 不扫数据行：只查 liveness + incarnation 两张表。
    public Optional<Long> liveIncarnationForUser(String userId, String cid, String sid) {
        List<Long> rows = this.jdbc.queryForList(
                "SELECT i.id FROM cid_liveness l "
                        + "JOIN slot_incarnation i ON i.cid_id = l.cid_id "
                        + "WHERE l.user_id = ? AND l.cid = ? AND i.sid = ? AND i.retired = 0 "
                        + "ORDER BY i.incarnation DESC LIMIT 1",
                Long.class, userId, cid, sid);
        return rows.stream().findFirst();
    }

    /// 取当前 live incarnation，没有就新建一个。**调用方必须已锁住该 cid 的 liveness 行。**
    ///
    /// `incarnation` 取新建行的自增 `id`（全局单调、删除后不复用）。不用 `max+1`：
    /// retired 行被 GC 删掉后 `max+1` 会复用编号，破坏「(cid_id, sid) 内单调」。
    public long resolveOrCreateIncarnation(String cidId, String sid, Instant now) {
        Optional<Long> live = lockLiveIncarnation(cidId, sid);
        if (live.isPresent()) {
            return live.get();
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        this.jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO slot_incarnation (cid_id, sid, incarnation, retired, created_at) "
                            + "VALUES (?, ?, 0, 0, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, cidId);
            ps.setString(2, sid);
            ps.setTimestamp(3, Timestamp.from(now));
            return ps;
        }, keyHolder);
        long id = keyHolder.getKey().longValue();
        this.jdbc.update("UPDATE slot_incarnation SET incarnation = ? WHERE id = ?", id, id);
        return id;
    }

    /// 把当前 incarnation 置 retired=1（幂等）。返回删除前是否存在存续 incarnation。
    public boolean retire(String userId, String cid, String sid) {
        Optional<String> cidId = lockCid(userId, cid);
        if (cidId.isEmpty()) {
            return false;
        }
        Optional<Long> live = lockLiveIncarnation(cidId.get(), sid);
        if (live.isEmpty()) {
            return false;
        }
        return retireLocked(live.get());
    }

    /// 在已锁住 liveness 行（并已确认 incarnation 仍 live）的前提下 retire，
    /// 供条件删除在同一事务里先校验前提再 retire。
    public boolean retireLocked(long incarnationId) {
        return this.jdbc.update("UPDATE slot_incarnation SET retired = 1 WHERE id = ? AND retired = 0",
                incarnationId) > 0;
    }

    /// `VersionRef` 使用的业务 incarnation 号（`slot_incarnation.incarnation`）。
    ///
    /// 与内部自增 `id` 目前相等，但对外比较只应使用业务号；定位当前版本时拿它。
    public long incarnationNumber(long incarnationId) {
        List<Long> rows = this.jdbc.queryForList(
                "SELECT incarnation FROM slot_incarnation WHERE id = ?",
                Long.class, incarnationId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("slot_incarnation row vanished: id=" + incarnationId);
        }
        return rows.get(0);
    }

    /// 全部数据面身份（GC 枚举用，不扫数据行）。
    public List<CidIdentity> identities() {
        return this.jdbc.query(
                "SELECT user_id, cid, cid_id FROM cid_liveness ORDER BY user_id, cid",
                (rs, rowNum) -> new CidIdentity(
                        rs.getString("user_id"), rs.getString("cid"), rs.getString("cid_id")));
    }

    /// 待回收的 retired incarnation（按 id 升序，单轮限量保证收敛可控）。
    public List<Long> retiredIncarnations(int limit) {
        return this.jdbc.queryForList(
                "SELECT id FROM slot_incarnation WHERE retired = 1 ORDER BY id LIMIT ?",
                Long.class, limit);
    }

    /// 某个 incarnation 属于哪个 cid_id（GC 回收前加锁用）。
    public Optional<String> incarnationCidId(long incarnationId) {
        List<String> rows = this.jdbc.queryForList(
                "SELECT cid_id FROM slot_incarnation WHERE id = ?", String.class, incarnationId);
        return rows.stream().findFirst();
    }

    /// 该 incarnation 是否仍存在且已 retired（GC 回收前的复核）。
    public boolean isRetired(long incarnationId) {
        Integer count = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM slot_incarnation WHERE id = ? AND retired = 1",
                Integer.class, incarnationId);
        return count != null && count > 0;
    }

    /// 按「子 → 父」删掉某个 incarnation 的全部数据行，最后删 incarnation 行本身。
    ///
    /// 热力图不在这里删：它是按 slot 名字聚合的活动历史，同一个 sid 重建后仍算同一个
    /// slot（issue #12 评论）。只有整个 cid 身份被回收时才清（见 [purgeIdentity]）。
    ///
    /// 外键 RESTRICT 是兜底：顺序错了会直接被数据库拒绝（GC 视为失败、下轮重试）。
    public void purgeIncarnation(long incarnationId) {
        this.jdbc.update("DELETE FROM slot_version WHERE incarnation_id = ?", incarnationId);
        this.jdbc.update("DELETE FROM slot WHERE incarnation_id = ?", incarnationId);
        this.jdbc.update("DELETE FROM slot_incarnation WHERE id = ?", incarnationId);
    }

    /// 删掉某个 cid_id 下**所有** incarnation 的数据行与热力图历史（不含 cid_liveness 行元数据）。
    public void purgeIdentity(String cidId) {
        this.jdbc.update(
                "DELETE h FROM slot_heat h JOIN cid_liveness l "
                        + "ON l.user_id = h.user_id AND l.cid = h.cid WHERE l.cid_id = ?", cidId);
        this.jdbc.update(
                "DELETE FROM slot_version WHERE incarnation_id IN "
                        + "(SELECT id FROM slot_incarnation WHERE cid_id = ?)", cidId);
        this.jdbc.update(
                "DELETE FROM slot WHERE incarnation_id IN "
                        + "(SELECT id FROM slot_incarnation WHERE cid_id = ?)", cidId);
        this.jdbc.update("DELETE FROM slot_incarnation WHERE cid_id = ?", cidId);
    }

    /// 删掉某个 `(user, cid)` 下还没回填 incarnation 的旧数据行（V8 之前的存量）。
    ///
    /// 只在「这个 cid 已经换了身份」时用：这些行属于旧身份，绝不能再挂到新身份上。
    public void purgeUnbackfilledRows(String userId, String cid) {
        this.jdbc.update("DELETE FROM slot_heat WHERE user_id = ? AND cid = ?", userId, cid);
        this.jdbc.update("DELETE FROM slot_version WHERE user_id = ? AND cid = ? AND incarnation_id IS NULL",
                userId, cid);
        this.jdbc.update("DELETE FROM slot WHERE user_id = ? AND cid = ? AND incarnation_id IS NULL",
                userId, cid);
    }

    /// 在 GC 事务内登记一次身份级归档清理；事务提交后由 GC 在事务外执行。
    public void enqueueArchivePurge(String eventId, String userId, String cid, Instant archivedAt,
            Instant createdAt) {
        this.jdbc.update(
                "INSERT INTO metadata_archive_outbox "
                        + "(event_id, kind, user_id, cid, archived_at, created_at) "
                        + "VALUES (?, 'PURGE', ?, ?, ?, ?)",
                eventId, userId, cid, Timestamp.from(archivedAt), Timestamp.from(createdAt));
    }

    /// 在 GC 事务内登记一条 incarnation 删除事件；槽位元数据随事件一起持久化。
    public void enqueueArchiveDeletion(String eventId, List<OutboxSlot> slots, Instant archivedAt,
            Instant createdAt) {
        if (slots.isEmpty()) {
            return;
        }
        List<Object[]> args = new ArrayList<>(slots.size());
        for (OutboxSlot slot : slots) {
            args.add(new Object[] {
                    eventId,
                    "DELETION",
                    slot.userId(),
                    slot.cid(),
                    slot.sid(),
                    slot.version(),
                    slot.incarnation(),
                    slot.size(),
                    Timestamp.from(slot.updatedAt()),
                    Timestamp.from(archivedAt),
                    Timestamp.from(createdAt)
            });
        }
        this.jdbc.batchUpdate(
                "INSERT INTO metadata_archive_outbox "
                        + "(event_id, kind, user_id, cid, sid, version, incarnation, size, "
                        + "updated_at, archived_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                args);
    }

    /// 按创建顺序读取待消费的 outbox 事件；每个事件的所有行一起返回，不会截断事件。
    public List<ArchiveOutboxEvent> pendingArchiveOutbox(int maxEvents) {
        int limit = Math.max(1, maxEvents);
        List<String> eventIds = this.jdbc.queryForList(
                "SELECT event_id FROM metadata_archive_outbox "
                        + "GROUP BY event_id ORDER BY MIN(id) LIMIT ?",
                String.class, limit);
        if (eventIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", Collections.nCopies(eventIds.size(), "?"));
        List<OutboxRow> rows = this.jdbc.query(
                "SELECT event_id, kind, user_id, cid, sid, version, incarnation, size, updated_at, archived_at "
                        + "FROM metadata_archive_outbox WHERE event_id IN (" + placeholders + ") "
                        + "ORDER BY id",
                (rs, rowNum) -> {
                    long version = rs.getLong("version");
                    Long nullableVersion = rs.wasNull() ? null : version;
                    long incarnation = rs.getLong("incarnation");
                    Long nullableIncarnation = rs.wasNull() ? null : incarnation;
                    long size = rs.getLong("size");
                    Long nullableSize = rs.wasNull() ? null : size;
                    Timestamp updatedAt = rs.getTimestamp("updated_at");
                    return new OutboxRow(
                            rs.getString("event_id"),
                            rs.getString("kind"),
                            rs.getString("user_id"),
                            rs.getString("cid"),
                            rs.getString("sid"),
                            nullableVersion,
                            nullableIncarnation,
                            nullableSize,
                            updatedAt == null ? null : updatedAt.toInstant(),
                            rs.getTimestamp("archived_at").toInstant());
                },
                eventIds.toArray());
        Map<String, OutboxAccumulator> byEvent = new LinkedHashMap<>();
        for (OutboxRow row : rows) {
            OutboxAccumulator acc = byEvent.computeIfAbsent(row.eventId(), id -> new OutboxAccumulator(
                    row.eventId(), row.kind(), row.userId(), row.cid(), row.archivedAt()));
            if ("DELETION".equals(row.kind())) {
                acc.slots.add(new OutboxSlot(row.userId(), row.cid(), row.sid(), row.version(),
                        row.incarnation(), row.size(), row.updatedAt()));
            }
        }
        List<ArchiveOutboxEvent> events = new ArrayList<>(eventIds.size());
        for (String eventId : eventIds) {
            OutboxAccumulator acc = byEvent.get(eventId);
            if (acc != null) {
                events.add(new ArchiveOutboxEvent(acc.eventId, acc.kind, acc.userId, acc.cid,
                        acc.archivedAt, List.copyOf(acc.slots)));
            }
        }
        return List.copyOf(events);
    }

    /// 归档事件已成功落盘/清理后，删除整组 outbox 行。
    public void deleteArchiveOutboxEvent(String eventId) {
        this.jdbc.update("DELETE FROM metadata_archive_outbox WHERE event_id = ?", eventId);
    }

    private record OutboxRow(String eventId, String kind, String userId, String cid, String sid,
            Long version, Long incarnation, Long size, Instant updatedAt, Instant archivedAt) {
    }

    private static final class OutboxAccumulator {
        private final String eventId;
        private final String kind;
        private final String userId;
        private final String cid;
        private final Instant archivedAt;
        private final List<OutboxSlot> slots = new ArrayList<>();

        private OutboxAccumulator(String eventId, String kind, String userId, String cid, Instant archivedAt) {
            this.eventId = eventId;
            this.kind = kind;
            this.userId = userId;
            this.cid = cid;
            this.archivedAt = archivedAt;
        }
    }

    /// 数据面身份（GC 的枚举条目）。
    public record CidIdentity(String userId, String cid, String cidId) {
    }

    /// outbox 中持久化的一条待归档 slot 元数据。
    public record OutboxSlot(String userId, String cid, String sid, long version, long incarnation,
            long size, Instant updatedAt) {
    }

    /// 一个待消费的归档事件：PURGE 没有 slots；DELETION 携带同批槽位。
    public record ArchiveOutboxEvent(String eventId, String kind, String userId, String cid,
            Instant archivedAt, List<OutboxSlot> slots) {
    }
}
