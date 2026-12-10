package top.bcw2.slotsync.storage;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/// MySQL 实现（方言 SQL 收口于此）。
///
/// 版本号 = `slot_version.id`（数据库自增 id）。写路径：先 `INSERT ... ON DUPLICATE KEY` 确保 slot 行
/// 存在并加锁（串行化同 slot 并发写），再插入版本行取回自增 id，最后把 slot 指向该 id。
/// 自增 id 按服务端接收顺序分配，即 LWW 的「服务端接收顺序」仲裁。
public class JdbcSlotStorage implements SlotStorage {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public JdbcSlotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate) {
        this.jdbc = dpJdbcTemplate;
        this.tx = dpTransactionTemplate;
    }

    @Override
    public long put(String userId, String cid, String sid, byte[] content) {
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);
        int size = content.length;
        return tx.execute(status -> {
            // 1) 确保 slot 行存在并持有行锁（首次插入 version=0 占位；已存在则 no-op 更新加锁）
            jdbc.update(
                    "INSERT INTO slot (user_id, cid, sid, version, size, created_at, updated_at) "
                            + "VALUES (?, ?, ?, 0, 0, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE user_id = user_id",
                    userId, cid, sid, ts, ts);
            // 2) 插入版本行，取回数据库自增 id 作为新版本号/ETag
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO slot_version (user_id, cid, sid, content, size, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, userId);
                ps.setString(2, cid);
                ps.setString(3, sid);
                ps.setBytes(4, content);
                ps.setLong(5, size);
                ps.setTimestamp(6, ts);
                return ps;
            }, keyHolder);
            long version = keyHolder.getKey().longValue();
            // 3) 把 slot 指向新版本
            jdbc.update(
                    "UPDATE slot SET version = ?, size = ?, updated_at = ? WHERE user_id = ? AND cid = ? AND sid = ?",
                    version, size, ts, userId, cid, sid);
            // 4) 写活动按 (user,cid,sid,日期) 预聚合，与写同事务 +1（W1-B 查询消费）。
            jdbc.update(
                    "INSERT INTO slot_heat (user_id, cid, sid, day, hits) VALUES (?, ?, ?, ?, 1) "
                            + "ON DUPLICATE KEY UPDATE hits = hits + 1",
                    userId, cid, sid, LocalDate.now());
            return version;
        });
    }

    @Override
    public SlotValue get(String userId, String cid, String sid) {
        List<SlotValue> rows = jdbc.query(
                "SELECT v.id, v.content FROM slot s JOIN slot_version v ON v.id = s.version "
                        + "WHERE s.user_id = ? AND s.cid = ? AND s.sid = ?",
                (rs, rowNum) -> new SlotValue(rs.getLong("id"), rs.getBytes("content")),
                userId, cid, sid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public boolean delete(String userId, String cid, String sid) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            int removed = jdbc.update("DELETE FROM slot WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
            jdbc.update("DELETE FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
            jdbc.update("DELETE FROM slot_heat WHERE user_id = ? AND cid = ? AND sid = ?", userId, cid, sid);
            return removed > 0;
        }));
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit) {
        List<SlotMeta> items = jdbc.query(
                "SELECT sid, version, size, updated_at FROM slot WHERE user_id = ? AND cid = ? "
                        + "ORDER BY sid LIMIT ? OFFSET ?",
                (rs, rowNum) -> SlotMeta.of(
                        rs.getString("sid"),
                        rs.getLong("version"),
                        rs.getLong("size"),
                        rs.getTimestamp("updated_at").toInstant()),
                userId, cid, limit, offset);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM slot WHERE user_id = ? AND cid = ?", Long.class, userId, cid);
        return new SlotPage(items, total == null ? 0 : total);
    }

    @Override
    public VersionPage listVersions(String userId, String cid, String sid, int offset, int limit) {
        List<VersionMeta> items = jdbc.query(
                "SELECT id, created_at, size, is_checkpoint, content_reclaimed FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? ORDER BY id LIMIT ? OFFSET ?",
                (rs, rowNum) -> VersionMeta.of(
                        rs.getLong("id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("size"),
                        rs.getBoolean("is_checkpoint"),
                        !rs.getBoolean("content_reclaimed")),
                userId, cid, sid, limit, offset);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ?",
                Long.class, userId, cid, sid);
        return new VersionPage(items, total == null ? 0 : total);
    }

    @Override
    public VersionContent getVersion(String userId, String cid, String sid, long version) {
        List<VersionContent> rows = jdbc.query(
                "SELECT content FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? AND id = ?",
                (rs, rowNum) -> {
                    byte[] content = rs.getBytes("content");
                    return content == null ? VersionContent.reclaimed() : VersionContent.found(content);
                },
                userId, cid, sid, version);
        return rows.isEmpty() ? VersionContent.notFound() : rows.get(0);
    }

    @Override
    public List<VersionRow> listVersionRows(String userId, String cid, String sid) {
        return jdbc.query(
                "SELECT id, created_at, size, is_checkpoint, content_reclaimed FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? ORDER BY id",
                (rs, rowNum) -> new VersionRow(
                        rs.getLong("id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("size"),
                        rs.getBoolean("is_checkpoint"),
                        rs.getBoolean("content_reclaimed")),
                userId, cid, sid);
    }

    @Override
    public List<String> listSlotIds(String userId, String cid) {
        return jdbc.queryForList(
                "SELECT sid FROM slot WHERE user_id = ? AND cid = ?", String.class, userId, cid);
    }

    @Override
    public List<String> listCids(String userId) {
        return jdbc.queryForList(
                "SELECT DISTINCT cid FROM slot WHERE user_id = ? ORDER BY cid ASC", String.class, userId);
    }

    /// 保留字节 = `slot_version` 里**未回收**版本的 size 之和。
    ///
    /// 为什么不是 `slot.size`（当前值大小）：`slot.size` 只记最新版本，历史版本的内容
    /// 照样占着库里的字节；只算它就等于给「反复写新版本」开了配额后门。
    /// 为什么排除 `content_reclaimed = 1`：那行的内容已被 GC 置空，只剩元数据，不占字节。
    @Override
    public long totalBytes(String userId, String cid) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(size), 0) FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND content_reclaimed = 0",
                Long.class, userId, cid);
        return sum == null ? 0L : sum;
    }

    @Override
    public long totalBytes(String userId) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(size), 0) FROM slot_version WHERE user_id = ? AND content_reclaimed = 0",
                Long.class, userId);
        return sum == null ? 0L : sum;
    }

    @Override
    public List<HeatmapDay> heatmap(String userId, String cid, LocalDate start, LocalDate end) {
        StringBuilder sql = new StringBuilder(
                "SELECT day, SUM(hits) AS hits FROM slot_heat WHERE user_id = ? AND day BETWEEN ? AND ?");
        if (cid != null) {
            sql.append(" AND cid = ?");
        }
        sql.append(" GROUP BY day ORDER BY day");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(start);
        args.add(end);
        if (cid != null) {
            args.add(cid);
        }
        return jdbc.query(sql.toString(),
                (rs, rowNum) -> new HeatmapDay(rs.getDate("day").toLocalDate(), rs.getLong("hits")),
                args.toArray());
    }

    @Override
    public void markCheckpoints(List<Long> versionIds) {
        for (Long id : versionIds) {
            jdbc.update("UPDATE slot_version SET is_checkpoint = 1 WHERE id = ?", id);
        }
    }

    @Override
    public void reclaimContents(List<Long> versionIds) {
        for (Long id : versionIds) {
            jdbc.update("UPDATE slot_version SET content = NULL, content_reclaimed = 1 WHERE id = ?", id);
        }
    }
}
