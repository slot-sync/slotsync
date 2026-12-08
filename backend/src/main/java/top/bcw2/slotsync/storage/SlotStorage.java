package top.bcw2.slotsync.storage;

import java.util.List;

/// 存储 backend 接口（MySQL 唯一数据源；方言 SQL 收口于实现类）。
///
/// 寻址 = (user, cid, sid) 三元组；版本号 = `slot_version.id`（数据库自增 id）。
/// 归属：W1 数据平面流，其他流不得改动本包文件。
public interface SlotStorage {

    /// 盲写：分配下一版本号并落库，返回新版本号。
    long put(String userId, String cid, String sid, byte[] content);

    /// 读当前值；slot 不存在（或已删除）返回 null。
    SlotValue get(String userId, String cid, String sid);

    /// 删除该 slot 全部版本与内容，返回删除前是否存在。
    boolean delete(String userId, String cid, String sid);

    /// 列表：按 sid 字典序取 `[offset, offset+limit)` 区间，并返回当前总条目数。
    SlotPage list(String userId, String cid, int offset, int limit);

    /// 历史版本列表：按版本号升序取 `[offset, offset+limit)` 区间 + 总数。
    VersionPage listVersions(String userId, String cid, String sid, int offset, int limit);

    /// 按版本读值（区分不存在/已回收）。
    VersionContent getVersion(String userId, String cid, String sid, long version);

    /// 该 slot 全部版本行（保留引擎用；按版本号升序）。
    List<VersionRow> listVersionRows(String userId, String cid, String sid);

    /// 该 cid 下全部存续 slot 的 sid（保留引擎遍历用）。
    List<String> listSlotIds(String userId, String cid);

    /// 晋升为 checkpoint（单调，一旦为 true 永久为 true）。
    void markCheckpoints(List<Long> versionIds);

    /// 回收内容字节（置空 content、标记 reclaimed；元数据保留）。
    void reclaimContents(List<Long> versionIds);
}
