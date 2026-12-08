package top.bcw2.slotsync.storage;

import java.time.Instant;

/// 供保留引擎使用的版本行（含存活时长计算所需的创建时间）。
public record VersionRow(long id, Instant createdAt, long size, boolean checkpoint, boolean reclaimed) {
}
