package top.bcw2.slotsync.metadata;

import java.time.Instant;

/// 查询结果：某条归档删除事件的时间与被删除的 slot 元数据。
public record ArchivedMetadataRecord(Instant archivedAt, ArchivedSlotMetadata metadata) {
}
