package top.bcw2.slotsync.storage;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 列表条目元数据（协议 SlotMeta：`{sid, version, incarnation, size, updated_at}`）。
///
/// 时间戳在构造期格式化为协议字符串（ISO 8601 UTC，秒精度）。
/// `version` 是当前 incarnation 内的版本号；`incarnation` 让客户端在重建后仍能正确比较。
public record SlotMeta(String sid, long version, long incarnation, long size, String updated_at) {

    public static SlotMeta of(String sid, VersionRef version, long size, Instant updatedAt) {
        return new SlotMeta(sid, version.version(), version.incarnation(), size, Timestamps.format(updatedAt));
    }
}
