package top.bcw2.slotsync.storage;

/// 按版本读值结果（control-plane-v1.md §4）：
/// 版本不存在 → NOT_FOUND（404）；内容已回收 → RECLAIMED（410）；否则 FOUND + content。
public record VersionContent(Status status, byte[] content) {

    public enum Status {
        FOUND,
        RECLAIMED,
        NOT_FOUND
    }

    public static VersionContent found(byte[] content) {
        return new VersionContent(Status.FOUND, content);
    }

    public static VersionContent reclaimed() {
        return new VersionContent(Status.RECLAIMED, null);
    }

    public static VersionContent notFound() {
        return new VersionContent(Status.NOT_FOUND, null);
    }
}
