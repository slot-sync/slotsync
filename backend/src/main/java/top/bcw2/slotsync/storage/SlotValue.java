package top.bcw2.slotsync.storage;

/// 单个 slot 的当前版本、内容与实际写入者。
///
/// 版本是 `(incarnation, version)`：`version` 在每个 incarnation 内从 1 开始；
/// 内容为 opaque bytes。actorId 对旧调用保持兼容，共享写入时与 owner 不同。
public record SlotValue(VersionRef version, byte[] content, String actorId) {
    public SlotValue(VersionRef version, byte[] content) {
        this(version, content, null);
    }
}
