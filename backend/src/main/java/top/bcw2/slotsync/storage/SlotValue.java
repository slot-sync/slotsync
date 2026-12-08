package top.bcw2.slotsync.storage;

/// 单个 slot 的当前版本与内容。
///
/// 内容为 opaque bytes（可为 null，仅 GC 后出现，W1-B）。
public record SlotValue(long version, byte[] content) {
}
