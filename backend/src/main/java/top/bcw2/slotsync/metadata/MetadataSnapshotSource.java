package top.bcw2.slotsync.metadata;

import java.util.List;

/// 一次元数据采样的数据来源；生产实现走数据面数据库，测试可注入假数据。
@FunctionalInterface
public interface MetadataSnapshotSource {

    /// 读取当前所有活跃 slot 的元数据。返回顺序不要求有序，[MetadataSnapshot] 会统一排序。
    List<ArchivedSlotMetadata> capture();
}
