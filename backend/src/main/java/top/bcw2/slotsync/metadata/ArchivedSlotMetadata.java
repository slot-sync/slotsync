package top.bcw2.slotsync.metadata;

import java.time.Instant;
import java.util.Objects;

/// 一条被归档的 slot 元数据：只描述 slot，不含内容。
///
/// 字段与数据面表一致：`(user_id, cid, sid)` 定位 slot，`version` / `incarnation` / `size` 描述当前状态，
/// `updated_at` 是数据面最后一次写入的时间。`incarnation` 是 `slot.incarnation_id`。
public record ArchivedSlotMetadata(
        String userId,
        String cid,
        String sid,
        long version,
        long incarnation,
        long size,
        Instant updatedAt) {

    public ArchivedSlotMetadata {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(cid, "cid");
        Objects.requireNonNull(sid, "sid");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }
}
