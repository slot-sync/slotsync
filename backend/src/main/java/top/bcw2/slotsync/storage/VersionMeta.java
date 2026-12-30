package top.bcw2.slotsync.storage;

import java.time.Instant;

import top.bcw2.slotsync.common.Timestamps;

/// 历史版本元数据：包含写入者与版本绑定的 SHA-256（内容已回收时摘要为 null）。
public record VersionMeta(long version, long incarnation, String created_at, long size,
        boolean is_checkpoint, boolean content_available, String actor_id, String sha256) {

    public static VersionMeta of(long version, long incarnation, Instant createdAt, long size,
            boolean isCheckpoint, boolean contentAvailable) {
        return of(version, incarnation, createdAt, size, isCheckpoint, contentAvailable, null);
    }

    public static VersionMeta of(long version, long incarnation, Instant createdAt, long size,
            boolean isCheckpoint, boolean contentAvailable, String actorId) {
        return new VersionMeta(version, incarnation, Timestamps.format(createdAt), size, isCheckpoint,
                contentAvailable, actorId, null);
    }

    public VersionMeta withDigest(String digest) {
        return new VersionMeta(this.version, this.incarnation, this.created_at, this.size,
                this.is_checkpoint, this.content_available, this.actor_id, digest);
    }
}
