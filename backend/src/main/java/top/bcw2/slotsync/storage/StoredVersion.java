package top.bcw2.slotsync.storage;

/// 一个版本的**存储形态**（issue #18 的 delta 转发用）：编码、参考 checkpoint、原始落库字节。
///
/// @param version     对外版本号（当前 incarnation 内）
/// @param incarnation incarnation id
/// @param encoding    `full` | `zstd_delta`
/// @param baseVersion delta 的参考 checkpoint（full 为 null；同 incarnation 的公开版本号）
/// @param size        全量字节数（API 口径）
/// @param stored      实际落库的字节（full = 全量；delta = delta）
public record StoredVersion(long version, long incarnation, String encoding, Long baseVersion, long size,
        byte[] stored) {
}
