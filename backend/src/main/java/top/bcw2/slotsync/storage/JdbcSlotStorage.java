package top.bcw2.slotsync.storage;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.github.luben.zstd.Zstd;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.oauth.QuotaProperties;

/// MySQL 实现（方言 SQL 收口于此）。
///
/// 版本号 = `slot_version.id`（数据库自增 id）。写路径：先 `INSERT ... ON DUPLICATE KEY` 确保 slot 行
/// 存在并加锁（串行化同 slot 并发写），再插入版本行取回自增 id，最后把 slot 指向该 id。
/// 自增 id 按服务端接收顺序分配，即 LWW 的「服务端接收顺序」仲裁。
///
/// 存储形态（issue #17）：版本值可存成**对某个 checkpoint 的 zstd delta**（星形，深度恒 1）。
/// - 写：新版本以当前最新 checkpoint 为参考字典压缩；delta 不比全量小就存全量。
/// - 读：delta 先取参考 checkpoint 内容再 `--patch-from` 还原，API 永远返回全量。
/// - checkpoint 晋升时**物化**（delta → 全量），保证任何 delta 的参考永远是全量，深度恒 1。
/// - 配额按 `stored_size`（实际落库字节）算，不是全量 size。
public class JdbcSlotStorage implements SlotStorage {

    /// zstd 压缩等级（与 `zstd -3` 对齐；delta 本身很小，等级影响有限）。
    private static final int ZSTD_LEVEL = 3;

    private static final String ENCODING_FULL = "full";

    private static final String ENCODING_DELTA = "zstd_delta";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final QuotaProperties quota;

    public JdbcSlotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate,
            QuotaProperties quota) {
        this.jdbc = dpJdbcTemplate;
        this.tx = dpTransactionTemplate;
        this.quota = quota;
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
            // 2) 选编码：以当前最新 checkpoint（全量）为参考压 delta；压不动就存全量。
            Stored stored = encode(userId, cid, sid, content);
            // 3) 插入版本行，取回数据库自增 id 作为新版本号/ETag
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO slot_version (user_id, cid, sid, content, size, created_at, encoding, base_version, stored_size) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, userId);
                ps.setString(2, cid);
                ps.setString(3, sid);
                ps.setBytes(4, stored.content());
                ps.setLong(5, size);
                ps.setTimestamp(6, ts);
                ps.setString(7, stored.encoding());
                if (stored.baseVersion() == null) {
                    ps.setNull(8, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(8, stored.baseVersion());
                }
                ps.setLong(9, stored.storedSize());
                return ps;
            }, keyHolder);
            long version = keyHolder.getKey().longValue();
            // 4) 把 slot 指向新版本
            jdbc.update(
                    "UPDATE slot SET version = ?, size = ?, updated_at = ? WHERE user_id = ? AND cid = ? AND sid = ?",
                    version, size, ts, userId, cid, sid);
            // 5) 写活动按 (user,cid,sid,日期) 预聚合，与写同事务 +1（W1-B 查询消费）。
            jdbc.update(
                    "INSERT INTO slot_heat (user_id, cid, sid, day, hits) VALUES (?, ?, ?, ?, 1) "
                            + "ON DUPLICATE KEY UPDATE hits = hits + 1",
                    userId, cid, sid, LocalDate.now());
            return version;
        });
    }

    /// 决定这个版本存全量还是 delta。
    private Stored encode(String userId, String cid, String sid, byte[] content) {
        List<Checkpoint> checkpoints = jdbc.query(
                "SELECT id, content FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? "
                        + "AND is_checkpoint = 1 AND content IS NOT NULL ORDER BY id DESC LIMIT 1",
                (rs, rowNum) -> new Checkpoint(rs.getLong("id"), rs.getBytes("content")),
                userId, cid, sid);
        if (checkpoints.isEmpty()) {
            return new Stored(content, ENCODING_FULL, null, content.length);
        }
        Checkpoint base = checkpoints.get(0);
        byte[] delta = Zstd.compressUsingDict(content, base.content(), ZSTD_LEVEL);
        if (delta.length >= content.length) {
            return new Stored(content, ENCODING_FULL, null, content.length);
        }
        return new Stored(delta, ENCODING_DELTA, base.id(), delta.length);
    }

    @Override
    public SlotValue get(String userId, String cid, String sid) {
        List<SlotValue> rows = jdbc.query(
                "SELECT v.id, v.content, v.encoding, v.base_version, v.size FROM slot s "
                        + "JOIN slot_version v ON v.id = s.version "
                        + "WHERE s.user_id = ? AND s.cid = ? AND s.sid = ?",
                (rs, rowNum) -> new SlotValue(
                        rs.getLong("id"),
                        restore(userId, cid, sid, rs.getBytes("content"), rs.getString("encoding"),
                                rs.getObject("base_version", Long.class), rs.getLong("size"))),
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
                "SELECT content, encoding, base_version, size, content_reclaimed FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? AND id = ?",
                (rs, rowNum) -> {
                    byte[] stored = rs.getBytes("content");
                    if (stored == null) {
                        return VersionContent.reclaimed();
                    }
                    byte[] content = restore(userId, cid, sid, stored, rs.getString("encoding"),
                            rs.getObject("base_version", Long.class), rs.getLong("size"));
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

    /// 保留字节 = 实际落库字节之和（`stored_size`：全量 = size，delta = delta 长度）。
    @Override
    public long totalBytes(String userId, String cid) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(stored_size), 0) FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND content_reclaimed = 0",
                Long.class, userId, cid);
        return sum == null ? 0L : sum;
    }

    @Override
    public long totalBytes(String userId) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(stored_size), 0) FROM slot_version WHERE user_id = ? AND content_reclaimed = 0",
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

    /// 晋升 checkpoint 前先**物化**（delta → 全量）：保证任何 delta 的参考都是全量，星形深度恒 1。
    /// 物化 + 标记在同一事务里，避免出现「已标 checkpoint 但参考仍是 delta」的中间态。
    @Override
    public void markCheckpoints(List<Long> versionIds) {
        tx.executeWithoutResult(status -> {
            for (Long id : versionIds) {
                materializeRow(id);
                jdbc.update("UPDATE slot_version SET is_checkpoint = 1 WHERE id = ?", id);
            }
        });
    }

    /// 回收内容字节。base 生命周期守卫（issue #18）：回收某个 checkpoint 前，先把依赖它的 delta
    /// **物化成全量**，整批在一个事务里完成——要么全部自包含，要么什么都不改。
    ///
    /// 物化后若超过用户配额，整体回滚、checkpoint 保留，并记录 attempts / last_error 供下轮扫描参考。
    @Override
    public void reclaimContents(List<Long> versionIds) {
        try {
            tx.executeWithoutResult(status -> {
                for (Long id : versionIds) {
                    List<Long> dependents = jdbc.queryForList(
                            "SELECT id FROM slot_version WHERE base_version = ?", Long.class, id);
                    for (Long dependent : dependents) {
                        materializeRow(dependent);
                    }
                }
                // 配额按**物化后**的保留字节判定，不是当前值；超限整体回滚。
                for (String user : usersOf(versionIds)) {
                    long used = totalBytes(user);
                    if (used > this.quota.getMaxUserBytes()) {
                        throw new QuotaExceededException(user, used, this.quota.getMaxUserBytes());
                    }
                }
                for (Long id : versionIds) {
                    jdbc.update("UPDATE slot_version SET content = NULL, content_reclaimed = 1 WHERE id = ?", id);
                }
            });
        } catch (QuotaExceededException ex) {
            recordReclaimFailure(versionIds, ex.getMessage());
            throw ex;
        }
    }

    private List<String> usersOf(List<Long> versionIds) {
        if (versionIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(versionIds.size(), "?"));
        return jdbc.queryForList(
                "SELECT DISTINCT user_id FROM slot_version WHERE id IN (" + placeholders + ")",
                String.class, versionIds.toArray());
    }

    /// 回滚后记录一次失败：checkpoint 保留，下轮扫描会看到 attempts / last_error。
    private void recordReclaimFailure(List<Long> versionIds, String error) {
        for (Long id : versionIds) {
            jdbc.update(
                    "UPDATE slot_version SET reclaim_attempts = reclaim_attempts + 1, reclaim_last_error = ? WHERE id = ?",
                    error, id);
        }
    }

    @Override
    public Optional<StoredVersion> storedVersion(String userId, String cid, String sid, long version) {
        List<StoredVersion> rows = jdbc.query(
                "SELECT id, encoding, base_version, size, content FROM slot_version "
                        + "WHERE user_id = ? AND cid = ? AND sid = ? AND id = ?",
                (rs, rowNum) -> {
                    byte[] stored = rs.getBytes("content");
                    if (stored == null) {
                        return null;
                    }
                    return new StoredVersion(rs.getLong("id"), rs.getString("encoding"),
                            rs.getObject("base_version", Long.class), rs.getLong("size"), stored);
                },
                userId, cid, sid, version);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    @Override
    public List<Long> patches(String userId, String cid, String sid, long baseVersion) {
        return jdbc.queryForList(
                "SELECT id FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? AND base_version = ? ORDER BY id",
                Long.class, userId, cid, sid, baseVersion);
    }

    @Override
    public void materialize(String userId, String cid, String sid, long version) {
        materializeRow(version);
    }

    @Override
    public void deleteVersion(String userId, String cid, String sid, long version) {
        jdbc.update("DELETE FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? AND id = ?",
                userId, cid, sid, version);
    }

    @Override
    public Optional<Long> latestCheckpoint(String userId, String cid, String sid) {
        List<Long> rows = jdbc.queryForList(
                "SELECT MAX(id) FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? AND is_checkpoint = 1",
                Long.class, userId, cid, sid);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    /// 把一个 delta 版本还原成全量存回去（checkpoint 物化用）。
    private void materializeRow(long id) {
        List<Row> rows = jdbc.query(
                "SELECT user_id, cid, sid, encoding, base_version, content, size FROM slot_version WHERE id = ?",
                (rs, rowNum) -> new Row(
                        rs.getString("user_id"),
                        rs.getString("cid"),
                        rs.getString("sid"),
                        rs.getString("encoding"),
                        rs.getObject("base_version", Long.class),
                        rs.getBytes("content"),
                        rs.getLong("size")),
                id);
        if (rows.isEmpty()) {
            return;
        }
        Row row = rows.get(0);
        if (!ENCODING_DELTA.equals(row.encoding()) || row.content() == null) {
            return;
        }
        byte[] base = rawContent(row.userId(), row.cid(), row.sid(), row.baseVersion());
        if (base == null) {
            return; // 参考不可用：保持 delta（读路径会返回 reclaimed）
        }
        byte[] full = Zstd.decompress(row.content(), base, (int) row.size());
        jdbc.update(
                "UPDATE slot_version SET content = ?, encoding = ?, base_version = NULL, stored_size = ? WHERE id = ?",
                full, ENCODING_FULL, full.length, id);
    }

    /// 还原一个版本的完整内容；delta 参考不可用时返回 null。
    private byte[] restore(String userId, String cid, String sid, byte[] stored, String encoding,
            Long baseVersion, long size) {
        if (stored == null) {
            return null;
        }
        if (!ENCODING_DELTA.equals(encoding)) {
            return stored;
        }
        byte[] base = rawContent(userId, cid, sid, baseVersion);
        return base == null ? null : Zstd.decompress(stored, base, (int) size);
    }

    private byte[] rawContent(String userId, String cid, String sid, Long version) {
        if (version == null) {
            return null;
        }
        List<byte[]> rows = jdbc.query(
                "SELECT content FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ? AND id = ?",
                (rs, rowNum) -> rs.getBytes("content"), userId, cid, sid, version);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private record Checkpoint(long id, byte[] content) {
    }

    private record Stored(byte[] content, String encoding, Long baseVersion, long storedSize) {
    }

    private record Row(String userId, String cid, String sid, String encoding, Long baseVersion, byte[] content,
            long size) {
    }
}
