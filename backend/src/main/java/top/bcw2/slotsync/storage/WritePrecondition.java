package top.bcw2.slotsync.storage;

import java.util.ArrayList;
import java.util.List;

/// 写/删前提（issue #68）：HTTP `If-Match` / `If-None-Match` 在存储事务内求值。
///
/// 两个条件可以同时存在，按 RFC 9110 §13.2.2 先判 `If-Match` 再判 `If-None-Match`。
/// 存储层只拿到解析后的语义（`*` 或 tag 列表），不接触原始 header；
/// header 的语法 / 弱验证器 `W/` 校验由 [fromHeaders] 完成（非法一律由入口层映射为 400）。
///
/// 前提判定与写版本号分配在同一个事务里（同一 `cid_liveness` 行锁内），
/// 因此不会出现「读到不存在 → 前提通过 → 另一个写先落库」的 TOCTOU。
public record WritePrecondition(TagCondition ifMatch, TagCondition ifNoneMatch) {

    /// 无前提：等同老客户端的盲写 / 幂等删除。
    public static final WritePrecondition NONE = new WritePrecondition(null, null);

    public WritePrecondition {
        ifMatch = ifMatch == null ? null : ifMatch.copy();
        ifNoneMatch = ifNoneMatch == null ? null : ifNoneMatch.copy();
    }

    /// 从原始 HTTP header 解析；`null` 表示该 header 不存在。
    ///
    /// 弱验证器 `W/`、空元素、无法解析的 tag 都抛 [IllegalArgumentException]，
    /// 由调用方按 `400` 处理；绝不会降级成盲写。
    public static WritePrecondition fromHeaders(String ifMatch, String ifNoneMatch) {
        return new WritePrecondition(
                parseCondition(ifMatch, "If-Match"),
                parseCondition(ifNoneMatch, "If-None-Match"));
    }

    /// 当前版本是否满足前提。`current == null` 表示 slot 不存在。
    public boolean isSatisfiedBy(VersionRef current) {
        if (this.ifMatch != null && !this.ifMatch.matches(current)) {
            return false;
        }
        if (this.ifNoneMatch != null && this.ifNoneMatch.matches(current)) {
            return false;
        }
        return true;
    }

    private static TagCondition parseCondition(String header, String name) {
        if (header == null) {
            return null;
        }
        List<VersionRef> tags = new ArrayList<>();
        boolean wildcard = false;
        for (String candidate : header.split(",")) {
            String trimmed = candidate.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("invalid " + name);
            }
            if (trimmed.startsWith("W/")) {
                throw new IllegalArgumentException("weak validators are not supported");
            }
            if ("*".equals(trimmed)) {
                wildcard = true;
                continue;
            }
            try {
                tags.add(VersionRef.parse(trimmed));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("invalid " + name, ex);
            }
        }
        return new TagCondition(wildcard, tags);
    }

    /// 一个实体标签条件：`*` 匹配任何存在的当前值；否则精确匹配 tag 列表。
    public record TagCondition(boolean wildcard, List<VersionRef> tags) {

        public TagCondition {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }

        TagCondition copy() {
            return new TagCondition(this.wildcard, this.tags);
        }

        /// 当前版本是否匹配该条件；`current == null` 永远不匹配（没有实体可匹配）。
        public boolean matches(VersionRef current) {
            if (current == null) {
                return false;
            }
            return this.wildcard || this.tags.contains(current);
        }
    }
}
