package top.bcw2.slotsync.storage;

/// 对外版本号的完整身份：`(incarnation, version)`。
///
/// `version` 在每个 incarnation 内从 1 开始递增；删除 slot 后重建会得到新的
/// incarnation，版本号重新从 1 开始。因此客户端比较必须带上 incarnation，
/// 只看 version 会把「重建后的 1」误判成「没变」。
///
/// 线上的 ETag / `X-*-Version` 用 {@link #token()} 的 `"<incarnation>:<version>"` 形式；
/// JSON 字段仍拆成两个整数，方便客户端直接比较。
public record VersionRef(long incarnation, long version) implements Comparable<VersionRef> {

    public String token() {
        return this.incarnation + ":" + this.version;
    }

    /// 解析 `"<incarnation>:<version>"`；格式非法抛 [IllegalArgumentException]。
    public static VersionRef parse(String token) {
        if (token == null) {
            throw new IllegalArgumentException("version token is null");
        }
        String normalized = token.trim();
        if (normalized.startsWith("W/")) {
            normalized = normalized.substring(2).trim();
        }
        if (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        int separator = normalized.indexOf(':');
        if (separator <= 0 || separator == normalized.length() - 1) {
            throw new IllegalArgumentException("invalid version token: " + token);
        }
        try {
            long incarnation = Long.parseLong(normalized.substring(0, separator));
            long version = Long.parseLong(normalized.substring(separator + 1));
            return new VersionRef(incarnation, version);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("invalid version token: " + token, ex);
        }
    }

    @Override
    public int compareTo(VersionRef other) {
        int byIncarnation = Long.compare(this.incarnation, other.incarnation);
        return byIncarnation != 0 ? byIncarnation : Long.compare(this.version, other.version);
    }
}
