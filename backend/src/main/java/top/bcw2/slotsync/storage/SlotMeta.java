package top.bcw2.slotsync.storage;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 列表条目元数据（协议 SlotMeta：`{sid, version, size, updated_at}`）。
///
/// 时间戳在构造期格式化为协议字符串（ISO 8601 UTC，秒精度）。
public record SlotMeta(String sid, long version, long size, String updated_at) {

    public static SlotMeta of(String sid, long version, long size, Instant updatedAt) {
        return new SlotMeta(sid, version, size, Timestamps.format(updatedAt));
    }
}
