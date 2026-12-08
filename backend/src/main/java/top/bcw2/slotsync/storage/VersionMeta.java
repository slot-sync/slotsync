package top.bcw2.slotsync.storage;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 历史版本元数据（control-plane-v1.md §4/§6：`{version, created_at, size, is_checkpoint, content_available}`）。
public record VersionMeta(long version, String created_at, long size, boolean is_checkpoint, boolean content_available) {

    public static VersionMeta of(long version, Instant createdAt, long size, boolean isCheckpoint, boolean contentAvailable) {
        return new VersionMeta(version, Timestamps.format(createdAt), size, isCheckpoint, contentAvailable);
    }
}
