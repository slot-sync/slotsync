package top.bcw2.slotsync.storage;

/// 单个 slot 的当前版本与内容。
///
/// 版本是 `(incarnation, version)`：`version` 在每个 incarnation 内从 1 开始；
/// 内容为 opaque bytes（可为 null，仅 GC 后出现，W1-B）。
public record SlotValue(VersionRef version, byte[] content) {
}
