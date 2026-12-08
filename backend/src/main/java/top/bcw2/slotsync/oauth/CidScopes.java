package top.bcw2.slotsync.oauth;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// scope 体系：按 cid 授权。
///
/// 权限点形态固定为 `client:{cid}:read`、`client:{cid}:write`；`write` 蕴含 `read`
/// 由服务端判定（{@link #grants(Collection, String, boolean)}），不要求 token 里同时出现两个值。
/// 授权粒度是 cid 而非单个 slot，因此 cid 下新建 slot 自动被已授 scope 覆盖。
///
/// 其余约定：`cid` 只允许 `[A-Za-z0-9._-]{1,128}`（同时约束 URL path 与 scope 字符串形态）。
public final class CidScopes {

    public static final String PREFIX = "client:";

    private static final String READ = "read";

    private static final String WRITE = "write";

    private static final Pattern CID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private static final Pattern SCOPE_PATTERN = Pattern.compile("client:([A-Za-z0-9._-]{1,128}):(read|write)");

    private CidScopes() {
    }

    /// `client:{cid}:read`；cid 非法时抛 {@link IllegalArgumentException}（调用方应为配置校验期）。
    public static String read(String cid) {
        return PREFIX + requireCid(cid) + ":" + READ;
    }

    /// `client:{cid}:write`。
    public static String write(String cid) {
        return PREFIX + requireCid(cid) + ":" + WRITE;
    }

    /// 单个 cid 的完整读写 scope 集合（SDK / WebUI 自签 token 的默认申请范围）。
    public static Set<String> both(String cid) {
        return new LinkedHashSet<>(List.of(read(cid), write(cid)));
    }

    public static boolean isCid(String cid) {
        return cid != null && CID_PATTERN.matcher(cid).matches();
    }

    public static boolean isValid(String scope) {
        return scope != null && SCOPE_PATTERN.matcher(scope).matches();
    }

    public static boolean isWrite(String scope) {
        return scope != null && scope.endsWith(":" + WRITE);
    }

    public static Optional<Parsed> parse(String scope) {
        if (scope == null) {
            return Optional.empty();
        }
        Matcher matcher = SCOPE_PATTERN.matcher(scope);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(new Parsed(matcher.group(1), WRITE.equals(matcher.group(2))));
    }

    public static Set<String> cids(Collection<String> scopes) {
        Set<String> cids = new LinkedHashSet<>();
        if (scopes != null) {
            scopes.forEach(scope -> parse(scope).ifPresent(parsed -> cids.add(parsed.cid())));
        }
        return cids;
    }

    /// 判定 `grantedScopes` 是否覆盖 `cid` 上所需的读/写权限；`write` 蕴含 `read`。
    public static boolean grants(Collection<String> grantedScopes, String cid, boolean write) {
        if (grantedScopes == null || !isCid(cid)) {
            return false;
        }
        if (write) {
            return grantedScopes.contains(write(cid));
        }
        return grantedScopes.contains(read(cid)) || grantedScopes.contains(write(cid));
    }

    /// 按 cid 聚合权限点，供授权确认页分组渲染；内层集合只含 `read`/`write`。
    public static Map<String, Set<String>> groupByCid(Collection<String> scopes) {
        Map<String, Set<String>> grouped = new LinkedHashMap<>();
        if (scopes == null) {
            return grouped;
        }
        for (String scope : scopes) {
            parse(scope).ifPresent(parsed ->
                    grouped.computeIfAbsent(parsed.cid(), key -> new LinkedHashSet<>())
                            .add(parsed.write() ? WRITE : READ));
        }
        return grouped;
    }

    private static String requireCid(String cid) {
        if (!isCid(cid)) {
            throw new IllegalArgumentException("invalid cid: " + cid);
        }
        return cid;
    }

    /// 解析后的权限点：cid + 是否写权限。
    public record Parsed(String cid, boolean write) {
    }
}