package top.bcw2.slotsync.storage;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 历史版本元数据（`GET .../versions`）：版本号是 per-incarnation 的，同时带 incarnation。
public record VersionMeta(long version, long incarnation, String created_at, long size,
        boolean is_checkpoint, boolean content_available) {

    public static VersionMeta of(long version, long incarnation, Instant createdAt, long size,
            boolean isCheckpoint, boolean contentAvailable) {
        return new VersionMeta(version, incarnation, Timestamps.format(createdAt), size, isCheckpoint,
                contentAvailable);
    }
}
