package top.bcw2.slotsync.oauth;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.util.StringUtils;

/// 客户端可申请的 scope 模板（动态注册的「scope-template 语义」）。
///
/// 本项目的权限点是 `client:{cid}:read|write`，而 cid 是用户在确认页上挑的，
/// 注册那一刻还不知道会有哪些 cid —— 所以 RFC 7591 的 `scope` 字段在这里存的是
/// **模板**：cid 段允许 `*` 通配。授权请求到达时（{@link CidScopeValidator}），
/// 请求里的每个具体 scope 都必须被注册时声明的某个模板覆盖。
///
/// 文法：`client:<cid 模式>:read|write`，cid 模式 = `[A-Za-z0-9._-]` 与 `*`
/// （`*` 匹配任意长度、可为空的同字符集片段）。`write` 模板同样覆盖 `read` 请求，
/// 与 {@link CidScopes#grants} 的「写蕴含读」一致。
///
/// 不带模板的 client（yaml 里静态配置的）维持原口径：只校验 scope 形态（见
/// {@link CidScopeValidator} 的历史行为），模板是**动态注册客户端的附加约束**。
public final class ScopeTemplate {

    /// `ClientSettings` 里的自定义键：模板字符串（空格分隔，原样保存）。
    public static final String SETTING_KEY = "scope-template";

    /// 明确登记成「没有模板」：动态注册时没传 `scope` 的 client 用这个，授权时一个 cid
    /// 权限点都申请不到（`openid` 不受模板约束）。与 `null` 区分——`null` 表示 client 身上
    /// 根本没有这个键，即 yaml 静态 client，不受模板约束。
    public static final ScopeTemplate NONE = new ScopeTemplate(List.of(), List.of());

    private static final Pattern TEMPLATE_PATTERN = Pattern.compile("client:([A-Za-z0-9._*-]{1,128}):(read|write)");

    /// 正则元字符：模板里除 `*` 外只允许 cid 字符集，理论上只剩 `.` 需要转义，
    /// 但按通用规则转义可以避免以后放宽字符集时出错。
    private static final String REGEX_META = "\\^$.|?+()[]{}";

    private final List<String> templates;

    private final List<Rule> rules;

    private ScopeTemplate(List<String> templates, List<Rule> rules) {
        this.templates = templates;
        this.rules = rules;
    }

    /// 从已登记的 client 读模板：yaml 静态 client 身上没有这个键 → null（不受模板约束）；
    /// 动态注册的 client 一定带着这个键，取值为空串即 {@link #NONE}（一个 cid 权限点都不许）。
    public static ScopeTemplate of(RegisteredClient client) {
        if (client == null || !client.getClientSettings().getSettings().containsKey(SETTING_KEY)) {
            return null;
        }
        String value = client.getClientSettings().getSetting(SETTING_KEY);
        return StringUtils.hasText(value) ? parse(value) : NONE;
    }

    /// 解析空格分隔的模板串；任一模板非法 → {@link IllegalArgumentException}，
    /// 调用方（注册校验 / yaml 配置装载）应在入口就把它变成 400 或启动失败。
    public static ScopeTemplate parse(String value) {
        List<String> templates = split(value);
        if (templates.isEmpty()) {
            throw new IllegalArgumentException("scope template must not be blank");
        }
        List<Rule> rules = new ArrayList<>(templates.size());
        for (String template : templates) {
            rules.add(compile(template));
        }
        return new ScopeTemplate(List.copyOf(templates), List.copyOf(rules));
    }

    /// 是否是可解析的模板串（校验用，不抛异常）。
    public static boolean isValid(String value) {
        List<String> templates = split(value);
        if (templates.isEmpty()) {
            return false;
        }
        for (String template : templates) {
            if (!TEMPLATE_PATTERN.matcher(template).matches()) {
                return false;
            }
        }
        return true;
    }

    /// 空格分隔的模板串（写回 `ClientSettings` / `oauth_client.scope_template`）。
    public String asString() {
        return String.join(" ", this.templates);
    }

    /// 模板原文（注册响应里按 RFC 7591 的 `scope` 字段回显）。
    public List<String> templates() {
        return this.templates;
    }

    /// 具体 scope 是否被模板覆盖；`write` 模板同时放行 `read` 请求。
    public boolean allows(String scope) {
        CidScopes.Parsed parsed = CidScopes.parse(scope).orElse(null);
        if (parsed == null) {
            return false;
        }
        for (Rule rule : this.rules) {
            if ((rule.write() || !parsed.write()) && rule.cid().matcher(parsed.cid()).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Rule compile(String template) {
        Matcher matcher = TEMPLATE_PATTERN.matcher(template);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("invalid scope template: " + template);
        }
        return new Rule(Pattern.compile(cidRegex(matcher.group(1))), "write".equals(matcher.group(2)));
    }

    /// `*` → 任意长度的 cid 片段；其余字符按字面量匹配。
    private static String cidRegex(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (char character : pattern.toCharArray()) {
            if (character == '*') {
                regex.append("[A-Za-z0-9._-]*");
            }
            else if (REGEX_META.indexOf(character) >= 0) {
                regex.append('\\').append(character);
            }
            else {
                regex.append(character);
            }
        }
        return regex.toString();
    }

    private static List<String> split(String value) {
        if (!StringUtils.hasText(value)) {
            return List.of();
        }
        return Arrays.stream(value.trim().split("\\s+")).filter(StringUtils::hasText).toList();
    }

    /// 编译后的模板：cid 段的正则 + 是否授予写权限。
    private record Rule(Pattern cid, boolean write) {
    }
}
