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
import top.bcw2.slotsync.oauth.QuotaLimits;

/// MySQL 实现（方言 SQL 收口于此）。
///
/// 对外版本号 = `(incarnation, slot_version.version)`：`version` 在每个 incarnation 内从 1
/// 开始单调递增；`slot_version.id` 只是内部自增主键（checkpoint/delta 引用用）。
/// 写路径：先确保 data-plane 身份与 incarnation 存在（issue #12），再用
/// `INSERT ... ON DUPLICATE KEY` 确保 slot 行存在并加锁，接着插入版本行取回内部 id 给
/// `slot.version` 指针，最后把 slot 指向它。版本号按服务端接收顺序分配，即 LWW 的
/// 「服务端接收顺序」仲裁。
///
/// **身份寻址（issue #12）**：`cid` 名字不是身份，`(cid_id, sid)` 的当前 `slot_incarnation`
/// 才是；所有数据行按 `incarnation_id` 读。slot 删除只把当前 incarnation 置 `retired=1`，
/// 数据行保留给 GC，之后写入会开新 incarnation。
///
/// 存储形态（issue #17）：版本值可存成**对某个 checkpoint 的 zstd delta**（星形，深度恒 1）。
/// - 写：新版本以当前 incarnation 里最新的 checkpoint 为参考字典压缩；delta 不比全量小就存全量。
/// - 读：delta 先取参考 checkpoint 内容再 `--patch-from` 还原，API 永远返回全量。
/// - checkpoint 晋升时**物化**（delta → 全量），保证任何 delta 的参考永远是全量，深度恒 1。
/// - 配额按 `stored_size`（实际落库字节）算，不是全量 size。
public class JdbcSlotStorage implements AttributedSlotStorage {

    /// zstd 压缩等级（与 `zstd -3` 对齐；delta 本身很小，等级影响有限）。
    private static final int ZSTD_LEVEL = 3;

    private static final String ENCODING_FULL = "full";

    private static final String ENCODING_DELTA = "zstd_delta";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final QuotaProperties quota;
    private final QuotaLimits quotaLimits;
    private final LivenessStore liveness;
    private final CidIdentitySource identities;

    public JdbcSlotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate,
            QuotaProperties quota, LivenessStore liveness, CidIdentitySource identities) {
        this(dpJdbcTemplate, dpTransactionTemplate, quota, liveness, identities, QuotaLimits.fixed(quota));
    }

    public JdbcSlotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate,
            QuotaProperties quota, LivenessStore liveness, CidIdentitySource identities,
            QuotaLimits quotaLimits) {
        this.jdbc = dpJdbcTemplate;
        this.tx = dpTransactionTemplate;
        this.quota = quota;
        this.quotaLimits = quotaLimits;
        this.liveness = liveness;
        this.identities = identities;
    }

    @Override
    public VersionRef put(String userId, String cid, String sid, byte[] content, WritePrecondition precondition) {
        return put(userId, cid, sid, content, precondition, userId);
    }

    @Override
    public VersionRef put(String userId, String cid, String sid, byte[] content, WritePrecondition precondition,
            String actorId) {
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);
        int size = content.length;
        WritePrecondition effective = precondition == null ? WritePrecondition.NONE : precondition;
        // 控制面是 cid 身份的权威：每次写都重新取，不复用上一次调用的答案（不变量 6）。
        // 取不到说明命名空间已被删（与检查并发），放弃写入，不能落 orphan。
        String requestedCidId = this.identities.cidId(userId, cid)
                .orElseThrow(() -> new CidGoneException(userId, cid));
        return this.tx.execute(status -> {
            // 1) 锁住 cid_liveness（同一 cid 的写/删/回收共用的序列化点），必要时懒创建
            String cidId = ensureCid(userId, cid, requestedCidId, now);
            // 2) 解析当前存续 incarnation；没有就新建（slot 删除后重建会得到新的 incarnation）
            long incarnationId = this.liveness.resolveOrCreateIncarnation(cidId, sid, now);
            // 3) 在同一个事务/锁内判定写前提（issue #68），修掉「先 get 再 put」的 TOCTOU。
            long incarnation = this.liveness.incarnationNumber(incarnationId);
            Long currentVersion = currentVersion(incarnationId);
            VersionRef current = currentVersion == null ? null : new VersionRef(incarnation, currentVersion);
            if (!effective.isSatisfiedBy(current)) {
                throw new PreconditionFailedException();
            }
            // 4) 版本号在 incarnation 内从 1 开始单调递增；liveness 行锁已串行化同 cid 的写。
            long version = this.jdbc.queryForObject(
                    "SELECT COALESCE(MAX(version), 0) + 1 FROM slot_version WHERE incarnation_id = ?",
                    Long.class, incarnationId);
            // 5) 确保 slot 行存在并持有行锁（`slot.version` 是内部 id 指针，首次插入 0 占位）
            this.jdbc.update(
                    "INSERT INTO slot (user_id, cid, sid, incarnation_id, version, size, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, 0, 0, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE user_id = user_id",
                    userId, cid, sid, incarnationId, ts, ts);
            // 6) 选编码：以当前 incarnation 里最新 checkpoint（全量）为参考压 delta；压不动就存全量。
            Stored stored = encode(incarnationId, content);
            // 7) 插入版本行，取回内部自增 id 给 `slot.version` 指针；对外版本号是 version。
            KeyHolder keyHolder = new GeneratedKeyHolder();
            this.jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO slot_version (user_id, cid, sid, incarnation_id, version, content, size, "
                                + "created_at, encoding, base_version, stored_size, actor_id) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, userId);
                ps.setString(2, cid);
                ps.setString(3, sid);
                ps.setLong(4, incarnationId);
                ps.setLong(5, version);
                ps.setBytes(6, stored.content());
                ps.setLong(7, size);
                ps.setTimestamp(8, ts);
                ps.setString(9, stored.encoding());
                if (stored.baseVersion() == null) {
                    ps.setNull(10, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(10, stored.baseVersion());
                }
                ps.setLong(11, stored.storedSize());
                ps.setString(12, actorId == null ? userId : actorId);
                return ps;
            }, keyHolder);
            long rowId = keyHolder.getKey().longValue();
            // 8) 把 slot 指向新版本（内部 id），对外返回 (incarnation, version)
            this.jdbc.update(
                    "UPDATE slot SET version = ?, size = ?, updated_at = ? WHERE incarnation_id = ?",
                    rowId, size, ts, incarnationId);
            // 9) 写活动按 (user, cid, sid, 日期) 预聚合，与写同事务 +1（W1-B 查询消费）。
            // 热力图是「同一个 slot 名字」的活动，不按 incarnation 区分（issue #12 评论）。
            this.jdbc.update(
                    "INSERT INTO slot_heat (user_id, cid, sid, day, hits) VALUES (?, ?, ?, ?, 1) "
                            + "ON DUPLICATE KEY UPDATE hits = hits + 1",
                    userId, cid, sid, LocalDate.now());
            return new VersionRef(incarnation, version);
        });
    }

    /// 当前 live incarnation 的当前版本号（`slot.version` 指针指向的版本）；不存在返回 null。
    /// 事务内用锁定读，确保读到最新已提交值。
    private Long currentVersion(long incarnationId) {
        List<Long> rows = this.jdbc.queryForList(
                "SELECT v.version FROM slot s JOIN slot_version v ON v.id = s.version "
                        + "WHERE s.incarnation_id = ? FOR UPDATE",
                Long.class, incarnationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /// 确保 `(user, cid)` 的 liveness 行存在，并返回**当前有效**的 cid_id。
    ///
    /// 正常路径只锁一次。例外是「同名 cid 删掉再注册」：库里还留着旧身份的 liveness 行
    /// （等 GC 回收），而控制面已经给了新 cid_id。此时再问一次控制面：
    /// - 库里旧身份仍是权威 → 说明本次读到的 cid_id 是过期答案，继续用库里的；
    /// - 控制面已换了身份 → 旧身份确定已死，就地回收它的数据再把名字让给新身份。
    private String ensureCid(String userId, String cid, String requestedCidId, Instant now) {
        String storedCidId = this.liveness.lockOrCreateCid(userId, cid, requestedCidId, now);
        if (storedCidId.equals(requestedCidId)) {
            return storedCidId;
        }
        String authoritative = this.identities.cidId(userId, cid)
                .orElseThrow(() -> new CidGoneException(userId, cid));
        if (authoritative.equals(storedCidId)) {
            // 本次请求读到的是旧身份（例如同名 cid 删掉再注册的窄窗口）：
            // 绝不能把旧身份的数据写进新身份，直接放弃，让客户端重试并重新查控制面。
            throw new CidGoneException(userId, cid);
        }
        // 旧身份已死：清掉它名下的 incarnation/数据行，再把 liveness 行换成新身份。
        this.liveness.purgeIdentity(storedCidId);
        this.liveness.purgeUnbackfilledRows(userId, cid);
        this.liveness.deleteCid(userId, cid);
        String created = this.liveness.lockOrCreateCid(userId, cid, authoritative, now);
        if (!created.equals(authoritative)) {
            throw new IllegalStateException("concurrent cid identity change for user=" + userId + " cid=" + cid);
        }
        return created;
    }

    /// 决定这个版本存全量还是 delta（只在当前 incarnation 内找参考 checkpoint）。
    private Stored encode(long incarnationId, byte[] content) {
        List<Checkpoint> checkpoints = this.jdbc.query(
                "SELECT version, content FROM slot_version WHERE incarnation_id = ? "
                        + "AND is_checkpoint = 1 AND content IS NOT NULL ORDER BY version DESC LIMIT 1",
                (rs, rowNum) -> new Checkpoint(rs.getLong("version"), rs.getBytes("content")),
                incarnationId);
        if (checkpoints.isEmpty()) {
            return new Stored(content, ENCODING_FULL, null, content.length);
        }
        Checkpoint base = checkpoints.get(0);
        byte[] delta = Zstd.compressUsingDict(content, base.content(), ZSTD_LEVEL);
        if (delta.length >= content.length) {
            return new Stored(content, ENCODING_FULL, null, content.length);
        }
        return new Stored(delta, ENCODING_DELTA, base.version(), delta.length);
    }

    @Override
    public SlotValue get(String userId, String cid, String sid) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return null;
        }
        List<SlotValue> rows = this.jdbc.query(
                "SELECT v.version, v.content, v.encoding, v.base_version, v.size, v.actor_id FROM slot s "
                        + "JOIN slot_version v ON v.id = s.version "
                        + "WHERE s.incarnation_id = ?",
                (rs, rowNum) -> new SlotValue(
                        new VersionRef(incarnationId, rs.getLong("version")),
                        restore(incarnationId, rs.getBytes("content"), rs.getString("encoding"),
                                rs.getObject("base_version", Long.class), rs.getLong("size")),
                        rs.getString("actor_id")),
                incarnationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /// 删除 slot：只把当前 incarnation 置 `retired=1`（幂等），数据行留给 GC。
    /// 提交后读路径解析不到这个 incarnation，写入会开新 incarnation。
    ///
    /// 条件删除（issue #68）：与 retire 在同一事务里判定前提，避免 TOCTOU。
    @Override
    public boolean delete(String userId, String cid, String sid, WritePrecondition precondition) {
        WritePrecondition effective = precondition == null ? WritePrecondition.NONE : precondition;
        return Boolean.TRUE.equals(this.tx.execute(status -> {
            Optional<String> cidId = this.liveness.lockCid(userId, cid);
            if (cidId.isEmpty()) {
                if (!effective.isSatisfiedBy(null)) {
                    throw new PreconditionFailedException();
                }
                return false;
            }
            Optional<Long> live = this.liveness.lockLiveIncarnation(cidId.get(), sid);
            if (live.isEmpty()) {
                if (!effective.isSatisfiedBy(null)) {
                    throw new PreconditionFailedException();
                }
                return false;
            }
            long incarnationId = live.get();
            long incarnation = this.liveness.incarnationNumber(incarnationId);
            Long currentVersion = currentVersion(incarnationId);
            VersionRef current = currentVersion == null ? null : new VersionRef(incarnation, currentVersion);
            if (!effective.isSatisfiedBy(current)) {
                throw new PreconditionFailedException();
            }
            return this.liveness.retireLocked(incarnationId);
        }));
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit) {
        // 一个 cid 下每个 sid 各有一个 live incarnation；按 liveness/incarnation 过滤即可。
        List<SlotMeta> items = this.jdbc.query(
                "SELECT s.sid, s.incarnation_id, v.version, s.size, s.updated_at FROM slot s "
                        + "JOIN slot_version v ON v.id = s.version "
                        + "JOIN slot_incarnation i ON i.id = s.incarnation_id "
                        + "JOIN cid_liveness l ON l.cid_id = i.cid_id "
                        + "WHERE l.user_id = ? AND l.cid = ? AND i.retired = 0 "
                        + "ORDER BY s.sid LIMIT ? OFFSET ?",
                (rs, rowNum) -> SlotMeta.of(
                        rs.getString("sid"),
                        new VersionRef(rs.getLong("incarnation_id"), rs.getLong("version")),
                        rs.getLong("size"),
                        rs.getTimestamp("updated_at").toInstant()),
                userId, cid, limit, offset);
        Long total = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM slot s "
                        + "JOIN slot_incarnation i ON i.id = s.incarnation_id "
                        + "JOIN cid_liveness l ON l.cid_id = i.cid_id "
                        + "WHERE l.user_id = ? AND l.cid = ? AND i.retired = 0",
                Long.class, userId, cid);
        return new SlotPage(items, total == null ? 0 : total);
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit, java.util.Set<String> sidPrefixes) {
        if (sidPrefixes.contains("")) return list(userId, cid, offset, limit);
        StringBuilder filter = new StringBuilder();
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(cid);
        for (String prefix : sidPrefixes) {
            if (!filter.isEmpty()) filter.append(" OR ");
            filter.append("s.sid LIKE ? ESCAPE '!'");
            String escaped = prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_");
            args.add(escaped + "%");
        }
        String from = " FROM slot s JOIN slot_version v ON v.id = s.version "
                + "JOIN slot_incarnation i ON i.id = s.incarnation_id "
                + "JOIN cid_liveness l ON l.cid_id = i.cid_id "
                + "WHERE l.user_id = ? AND l.cid = ? AND i.retired = 0 AND (" + filter + ") ";
        List<Object> page = new ArrayList<>(args);
        page.add(limit);
        page.add(offset);
        List<SlotMeta> items = this.jdbc.query("SELECT s.sid, s.incarnation_id, v.version, s.size, s.updated_at "
                        + from + "ORDER BY s.sid LIMIT ? OFFSET ?",
                (rs, rowNum) -> SlotMeta.of(rs.getString("sid"),
                        new VersionRef(rs.getLong("incarnation_id"), rs.getLong("version")),
                        rs.getLong("size"), rs.getTimestamp("updated_at").toInstant()), page.toArray());
        Long total = this.jdbc.queryForObject("SELECT COUNT(*)" + from, Long.class, args.toArray());
        return new SlotPage(items, total == null ? 0 : total);
    }

    @Override
    public VersionPage listVersions(String userId, String cid, String sid, int offset, int limit) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return new VersionPage(List.of(), 0);
        }
        List<VersionMeta> items = this.jdbc.query(
                "SELECT version, incarnation_id, created_at, size, is_checkpoint, content_reclaimed, actor_id "
                        + "FROM slot_version WHERE incarnation_id = ? ORDER BY version LIMIT ? OFFSET ?",
                (rs, rowNum) -> VersionMeta.of(
                        rs.getLong("version"),
                        rs.getLong("incarnation_id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("size"),
                        rs.getBoolean("is_checkpoint"),
                        !rs.getBoolean("content_reclaimed"),
                        rs.getString("actor_id")),
                incarnationId, limit, offset);
        Long total = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM slot_version WHERE incarnation_id = ?",
                Long.class, incarnationId);
        return new VersionPage(items, total == null ? 0 : total);
    }

    @Override
    public VersionContent getVersion(String userId, String cid, String sid, long version) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return VersionContent.notFound();
        }
        List<VersionContent> rows = this.jdbc.query(
                "SELECT content, encoding, base_version, size, content_reclaimed, actor_id FROM slot_version "
                        + "WHERE incarnation_id = ? AND version = ?",
                (rs, rowNum) -> {
                    byte[] stored = rs.getBytes("content");
                    if (stored == null) {
                        return VersionContent.reclaimed();
                    }
                    byte[] content = restore(incarnationId, stored, rs.getString("encoding"),
                            rs.getObject("base_version", Long.class), rs.getLong("size"));
                    return content == null ? VersionContent.reclaimed()
                            : VersionContent.found(content, rs.getString("actor_id"));
                },
                incarnationId, version);
        return rows.isEmpty() ? VersionContent.notFound() : rows.get(0);
    }

    @Override
    public List<VersionRow> listVersionRows(String userId, String cid, String sid) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return List.of();
        }
        return this.jdbc.query(
                "SELECT id, created_at, size, is_checkpoint, content_reclaimed FROM slot_version "
                        + "WHERE incarnation_id = ? ORDER BY id",
                (rs, rowNum) -> new VersionRow(
                        rs.getLong("id"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getLong("size"),
                        rs.getBoolean("is_checkpoint"),
                        rs.getBoolean("content_reclaimed")),
                incarnationId);
    }

    @Override
    public List<String> listSlotIds(String userId, String cid) {
        return this.jdbc.queryForList(
                "SELECT s.sid FROM slot s "
                        + "JOIN slot_incarnation i ON i.id = s.incarnation_id "
                        + "JOIN cid_liveness l ON l.cid_id = i.cid_id "
                        + "WHERE l.user_id = ? AND l.cid = ? AND i.retired = 0 ORDER BY s.sid ASC",
                String.class, userId, cid);
    }

    @Override
    public List<String> listCids(String userId) {
        return this.jdbc.queryForList(
                "SELECT DISTINCT l.cid FROM cid_liveness l "
                        + "JOIN slot_incarnation i ON i.cid_id = l.cid_id AND i.retired = 0 "
                        + "JOIN slot s ON s.incarnation_id = i.id "
                        + "WHERE l.user_id = ? ORDER BY l.cid ASC",
                String.class, userId);
    }

    /// 保留字节 = 实际落库字节之和（`stored_size`：全量 = size，delta = delta 长度）。
    /// 已删除（retired）但还没被 GC 回收的数据仍占物理空间，也仍然计入配额——
    /// 回收是异步的，配额是「库里真正存着的字节」，不能因为读路径不可见就提前释放。
    @Override
    public long totalBytes(String userId, String cid) {
        Long sum = this.jdbc.queryForObject(
                "SELECT COALESCE(SUM(v.stored_size), 0) FROM slot_version v "
                        + "JOIN slot_incarnation i ON i.id = v.incarnation_id "
                        + "JOIN cid_liveness l ON l.cid_id = i.cid_id "
                        + "WHERE l.user_id = ? AND l.cid = ? AND v.content_reclaimed = 0",
                Long.class, userId, cid);
        return sum == null ? 0L : sum;
    }

    @Override
    public long totalBytes(String userId) {
        Long sum = this.jdbc.queryForObject(
                "SELECT COALESCE(SUM(v.stored_size), 0) FROM slot_version v "
                        + "WHERE v.user_id = ? AND v.content_reclaimed = 0",
                Long.class, userId);
        return sum == null ? 0L : sum;
    }

    @Override
    public List<HeatmapDay> heatmap(String userId, String cid, LocalDate start, LocalDate end) {
        StringBuilder sql = new StringBuilder(
                "SELECT day, SUM(hits) AS hits FROM slot_heat "
                        + "WHERE user_id = ? AND day BETWEEN ? AND ?");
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
        return this.jdbc.query(sql.toString(),
                (rs, rowNum) -> new HeatmapDay(rs.getDate("day").toLocalDate(), rs.getLong("hits")),
                args.toArray());
    }

    /// 晋升 checkpoint 前先**物化**（delta → 全量）：保证任何 delta 的参考都是全量，星形深度恒 1。
    /// 物化 + 标记在同一事务里，避免出现「已标 checkpoint 但参考仍是 delta」的中间态。
    @Override
    public void markCheckpoints(List<Long> versionIds) {
        this.tx.executeWithoutResult(status -> {
            for (Long id : versionIds) {
                materializeRow(id);
                this.jdbc.update("UPDATE slot_version SET is_checkpoint = 1 WHERE id = ?", id);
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
            this.tx.executeWithoutResult(status -> {
                for (Long id : versionIds) {
                    List<VersionKey> keys = this.jdbc.query(
                            "SELECT incarnation_id, version FROM slot_version WHERE id = ?",
                            (rs, rowNum) -> new VersionKey(
                                    rs.getLong("incarnation_id"), rs.getLong("version")),
                            id);
                    for (VersionKey key : keys) {
                        List<Long> dependents = this.jdbc.queryForList(
                                "SELECT id FROM slot_version WHERE incarnation_id = ? AND base_version = ?",
                                Long.class, key.incarnationId(), key.version());
                        for (Long dependent : dependents) {
                            materializeRow(dependent);
                        }
                    }
                }
                // 配额按**物化后**的保留字节判定，不是当前值；超限整体回滚。
                for (String user : usersOf(versionIds)) {
                    long used = totalBytes(user);
                    long limit = this.quotaLimits.maxUserBytes(user);
                    if (used > limit) {
                        throw new QuotaExceededException(user, used, limit);
                    }
                }
                for (UserCid key : userCidsOf(versionIds)) {
                    long used = totalBytes(key.userId(), key.cid());
                    long limit = this.quotaLimits.maxCidBytes(key.userId(), key.cid());
                    if (used > limit) {
                        throw new QuotaExceededException(key.userId(), key.cid(), used, limit);
                    }
                }
                for (Long id : versionIds) {
                    this.jdbc.update("UPDATE slot_version SET content = NULL, content_reclaimed = 1 WHERE id = ?", id);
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
        return this.jdbc.queryForList(
                "SELECT DISTINCT user_id FROM slot_version WHERE id IN (" + placeholders + ")",
                String.class, versionIds.toArray());
    }

    private record UserCid(String userId, String cid) {
    }

    /// 这批版本涉及到的 (user, cid)：物化后同样要受 cid 级配额约束。
    private List<UserCid> userCidsOf(List<Long> versionIds) {
        if (versionIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(versionIds.size(), "?"));
        return this.jdbc.query(
                "SELECT DISTINCT user_id, cid FROM slot_version WHERE id IN (" + placeholders + ")",
                (rs, rowNum) -> new UserCid(rs.getString("user_id"), rs.getString("cid")),
                versionIds.toArray());
    }

    /// 回滚后记录一次失败：checkpoint 保留，下轮扫描会看到 attempts / last_error。
    private void recordReclaimFailure(List<Long> versionIds, String error) {
        for (Long id : versionIds) {
            this.jdbc.update(
                    "UPDATE slot_version SET reclaim_attempts = reclaim_attempts + 1, reclaim_last_error = ? WHERE id = ?",
                    error, id);
        }
    }

    @Override
    public Optional<StoredVersion> storedVersion(String userId, String cid, String sid, long version) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return Optional.empty();
        }
        List<StoredVersion> rows = this.jdbc.query(
                "SELECT version, encoding, base_version, size, content FROM slot_version "
                        + "WHERE incarnation_id = ? AND version = ?",
                (rs, rowNum) -> {
                    byte[] stored = rs.getBytes("content");
                    if (stored == null) {
                        return null;
                    }
                    return new StoredVersion(rs.getLong("version"), incarnationId, rs.getString("encoding"),
                            rs.getObject("base_version", Long.class), rs.getLong("size"), stored);
                },
                incarnationId, version);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    @Override
    public List<Long> patches(String userId, String cid, String sid, long baseVersion) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return List.of();
        }
        return this.jdbc.queryForList(
                "SELECT version FROM slot_version WHERE incarnation_id = ? AND base_version = ? ORDER BY version",
                Long.class, incarnationId, baseVersion);
    }

    @Override
    public void materialize(String userId, String cid, String sid, long version) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return;
        }
        List<Long> rows = this.jdbc.queryForList(
                "SELECT id FROM slot_version WHERE incarnation_id = ? AND version = ?",
                Long.class, incarnationId, version);
        if (!rows.isEmpty()) {
            materializeRow(rows.get(0));
        }
    }

    @Override
    public void deleteVersion(String userId, String cid, String sid, long version) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return;
        }
        this.jdbc.update("DELETE FROM slot_version WHERE incarnation_id = ? AND version = ?",
                incarnationId, version);
    }

    @Override
    public Optional<Long> latestCheckpoint(String userId, String cid, String sid) {
        Long incarnationId = this.liveness.liveIncarnationForUser(userId, cid, sid).orElse(null);
        if (incarnationId == null) {
            return Optional.empty();
        }
        List<Long> rows = this.jdbc.queryForList(
                "SELECT MAX(version) FROM slot_version WHERE incarnation_id = ? AND is_checkpoint = 1",
                Long.class, incarnationId);
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
    }

    /// 把一个 delta 版本还原成全量存回去（checkpoint 物化用）。
    private void materializeRow(long id) {
        List<Row> rows = this.jdbc.query(
                "SELECT incarnation_id, encoding, base_version, content, size FROM slot_version WHERE id = ?",
                (rs, rowNum) -> new Row(
                        rs.getLong("incarnation_id"),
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
        byte[] base = rawContent(row.incarnationId(), row.baseVersion());
        if (base == null) {
            return; // 参考不可用：保持 delta（读路径会返回 reclaimed）
        }
        byte[] full = Zstd.decompress(row.content(), base, (int) row.size());
        this.jdbc.update(
                "UPDATE slot_version SET content = ?, encoding = ?, base_version = NULL, stored_size = ? WHERE id = ?",
                full, ENCODING_FULL, full.length, id);
    }

    /// 还原一个版本的完整内容；delta 参考不可用时返回 null。
    private byte[] restore(long incarnationId, byte[] stored, String encoding, Long baseVersion, long size) {
        if (stored == null) {
            return null;
        }
        if (!ENCODING_DELTA.equals(encoding)) {
            return stored;
        }
        byte[] base = rawContent(incarnationId, baseVersion);
        return base == null ? null : Zstd.decompress(stored, base, (int) size);
    }

    /// 参考 checkpoint 用同 incarnation 的公开版本号定位。
    private byte[] rawContent(long incarnationId, Long version) {
        if (version == null) {
            return null;
        }
        List<byte[]> rows = this.jdbc.query(
                "SELECT content FROM slot_version WHERE incarnation_id = ? AND version = ?",
                (rs, rowNum) -> rs.getBytes("content"), incarnationId, version);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private record Checkpoint(long version, byte[] content) {
    }

    private record Stored(byte[] content, String encoding, Long baseVersion, long storedSize) {
    }

    private record VersionKey(long incarnationId, long version) {
    }

    private record Row(long incarnationId, String encoding, Long baseVersion, byte[] content, long size) {
    }
}
