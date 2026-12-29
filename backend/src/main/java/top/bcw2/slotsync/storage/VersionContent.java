package top.bcw2.slotsync.storage;

/// 按版本读值结果（control-plane-v1.md §4）：同时带实际写入者，供共享空间审计。
public record VersionContent(Status status, byte[] content, String actorId) {

    public enum Status {
        FOUND,
        RECLAIMED,
        NOT_FOUND
    }

    public static VersionContent found(byte[] content) {
        return new VersionContent(Status.FOUND, content, null);
    }

    public static VersionContent found(byte[] content, String actorId) {
        return new VersionContent(Status.FOUND, content, actorId);
    }

    public static VersionContent reclaimed() {
        return new VersionContent(Status.RECLAIMED, null, null);
    }

    public static VersionContent notFound() {
        return new VersionContent(Status.NOT_FOUND, null, null);
    }
}
