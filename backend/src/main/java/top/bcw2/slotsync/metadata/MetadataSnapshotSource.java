package top.bcw2.slotsync.metadata;

import java.util.List;

/// GC 删除事件元数据的数据来源；生产实现走数据面数据库，测试可注入假数据。
@FunctionalInterface
public interface MetadataSnapshotSource {

    /// 读取某个 incarnation 在被物理回收前的 slot 元数据。
    ///
    /// 调用时机是 GC 在事务中确认 incarnation 已 retired、即将删除数据行之前；
    /// 此时行仍存在，因此查询不能再用 `retired = 0` 过滤。incarnation 已不存在时返回空列表。
    List<ArchivedSlotMetadata> captureIncarnation(long incarnationId);
}
