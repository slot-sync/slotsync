package top.bcw2.slotsync.storage;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/// 存储 backend 接口（MySQL 唯一数据源；方言 SQL 收口于实现类）。
///
/// 寻址 = (user, cid, sid) 三元组；对外版本号 = `(incarnation, version)`（见 [VersionRef]），
/// `version` 在每个 incarnation 内从 1 开始。内部 checkpoint/delta 关系仍用
/// `slot_version.id`，不暴露给客户端。
/// 归属：W1 数据平面流，其他流不得改动本包文件。
public interface SlotStorage {

    /// 盲写：分配下一版本号并落库，返回新版本号。
    default VersionRef put(String userId, String cid, String sid, byte[] content) {
        return put(userId, cid, sid, content, WritePrecondition.NONE);
    }

    /// 条件写（issue #68）：前提判定与版本号分配在同一个存储事务内完成。
    ///
    /// 前提不满足抛 [PreconditionFailedException]，且不产生任何写入。
    VersionRef put(String userId, String cid, String sid, byte[] content, WritePrecondition precondition);

    /// 读当前值；slot 不存在（或已删除）返回 null。
    SlotValue get(String userId, String cid, String sid);

    /// 删除该 slot 全部版本与内容，返回删除前是否存在。
    default boolean delete(String userId, String cid, String sid) {
        return delete(userId, cid, sid, WritePrecondition.NONE);
    }

    /// 条件删除（issue #68）：前提判定与 retire 在同一个存储事务内完成。
    ///
    /// 前提不满足抛 [PreconditionFailedException]，且不改动任何数据。
    boolean delete(String userId, String cid, String sid, WritePrecondition precondition);

    /// 列表：按 sid 字典序取 `[offset, offset+limit)` 区间，并返回当前总条目数。
    SlotPage list(String userId, String cid, int offset, int limit);

    /// 前缀共享的过滤列表；默认实现保证其他存储后端也有正确语义，JDBC 实现下推过滤。
    default SlotPage list(String userId, String cid, int offset, int limit, java.util.Set<String> sidPrefixes) {
        if (sidPrefixes.contains("")) return list(userId, cid, offset, limit);
        List<SlotMeta> matching = list(userId, cid, 0, Integer.MAX_VALUE).items().stream()
                .filter(slot -> sidPrefixes.stream().anyMatch(prefix -> slot.sid().startsWith(prefix)))
                .toList();
        int from = Math.min(Math.max(offset, 0), matching.size());
        int to = Math.min(from + Math.max(limit, 0), matching.size());
        return new SlotPage(matching.subList(from, to), matching.size());
    }

    /// 历史版本列表：按版本号升序取 `[offset, offset+limit)` 区间 + 总数。
    VersionPage listVersions(String userId, String cid, String sid, int offset, int limit);

    /// 按版本读值（区分不存在/已回收）。
    VersionContent getVersion(String userId, String cid, String sid, long version);

    /// 该 slot 全部版本行（保留引擎用；按版本号升序）。
    List<VersionRow> listVersionRows(String userId, String cid, String sid);

    /// 该 cid 下全部存续 slot 的 sid（保留引擎遍历用）。
    List<String> listSlotIds(String userId, String cid);

    /// 该用户仍有 slot 数据的 cid（账号级删除后清理残留用；数据已空的 cid 不在其中）。
    List<String> listCids(String userId);

    /// 该用户该 cid 下**保留内容**的字节合计（所有未回收版本；内容被回收后只留元数据，不占字节）。
    ///
    /// 配额口径：只算「每个 slot 的最新版本」会漏掉历史版本占用的字节——那等于给
    /// 「反复写新版本」开了配额后门，所以口径统一为「库里真正存着的字节」。
    /// 用户总用量 = 该用户所有 cid 的保留字节之和（见 {@link #totalBytes(String)}）。
    long totalBytes(String userId, String cid);

    /// 该用户全部 cid 的保留字节合计 = 用户总用量（`GET /cp/v1/usage` 的 `used_bytes`）。
    long totalBytes(String userId);

    /// 热力图：按天汇总活动次数（`slot_heat.hits` 之和，只读聚合表，不扫版本元数据）。
    ///
    /// @param cid 只统计该 cid；null 表示该用户全部 cid
    /// @param start 起始日期（含）
    /// @param end 结束日期（含）
    List<HeatmapDay> heatmap(String userId, String cid, LocalDate start, LocalDate end);

    /// 晋升为 checkpoint（单调，一旦为 true 永久为 true）。
    void markCheckpoints(List<Long> versionIds);

    /// 回收内容字节（置空 content、标记 reclaimed；元数据保留）。
    void reclaimContents(List<Long> versionIds);

    /// 某个版本的存储形态（编码 + 参考 + 原始落库字节）；不存在或内容已回收返回 empty。
    Optional<StoredVersion> storedVersion(String userId, String cid, String sid, long version);

    /// 以 `baseVersion` 为参考的 delta 版本（星形的 patches）。
    List<Long> patches(String userId, String cid, String sid, long baseVersion);

    /// 把 delta 版本物化成全量（base 生命周期：回收参考前调用）。
    void materialize(String userId, String cid, String sid, long version);

    /// 删除单个版本行。
    void deleteVersion(String userId, String cid, String sid, long version);

    /// 该 slot 当前最新的 checkpoint 版本号。
    Optional<Long> latestCheckpoint(String userId, String cid, String sid);
}
