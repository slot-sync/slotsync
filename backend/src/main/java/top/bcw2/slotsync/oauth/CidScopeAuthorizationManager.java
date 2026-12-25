package top.bcw2.slotsync.oauth;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.util.AntPathMatcher;

/// 数据面请求的 scope 校验：取 path 中的目标 cid，要求 `SCOPE_client:{cid}:read`（写操作要求 write）。
///
/// 挂到 `/dp/**` 链的 `authorizeHttpRequests().access(...)`；未登录由资源服务器 401 先拦截，
/// 此处不足即 403（`AccessDeniedException` → 链上的 `insufficient_scope` handler）。
///
/// 路径与 {@code dataplane} 模块的约定一致：`/dp/v1/clients/{cid}` 与 `/dp/v1/clients/{cid}/**`。
/// 无法从路径解析出 cid 的请求（如未来的 `/dp/v1/me`）只要带任意有效 token 即放行本体路由，
/// cid 级权限由具体 handler 所需的 cid 再判——本类不越权猜测。
///
/// 但**命中 cid 路由、而 path 里的 cid 形态非法**时（不在 `[A-Za-z0-9._-]{1,128}` 内）
/// 一律拒绝：这类请求若按「非 cid 路由」放行就会跳过 scope 判定（fail-open），
/// 调用方可在非法 cid 命名的命名空间里读写——属于越权。
public final class CidScopeAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private static final List<String> CID_PATH_PATTERNS =
            List.of("/dp/v1/clients/{cid}", "/dp/v1/clients/{cid}/**");

    private static final String SCOPE_PREFIX = "SCOPE_";

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authenticationResponse,
            RequestAuthorizationContext context) {
        Authentication current = authenticationResponse.get();
        if (current == null || current instanceof AnonymousAuthenticationToken || !current.isAuthenticated()) {
            return new AuthorizationDecision(false);
        }
        HttpServletRequest request = context.getRequest();
        String path = request.getRequestURI().substring(request.getContextPath().length());
        for (String pattern : CID_PATH_PATTERNS) {
            if (PATH_MATCHER.match(pattern, path)) {
                Map<String, String> variables = PATH_MATCHER.extractUriTemplateVariables(pattern, path);
                String cid = variables.get("cid");
                if (!CidScopes.isCid(cid)) {
                    // 命中 cid 路由但 cid 形态非法 → 不能当成「非 cid 路由」放行：
                    // 放行会跳过 scope 判定（fail-open），让调用方在非法 cid 的命名空间里读写。
                    return new AuthorizationDecision(false);
                }
                return new AuthorizationDecision(
                        CidScopes.grants(scopeAuthorities(current), cid, requiresWrite(request.getMethod())));
            }
        }
        // 非 cid 路由（如未来的 /dp/v1/me）：带任意有效 token 即放行本体路由， 
        // cid 级权限由具体 handler 所需的 cid 再判——本类不越权猜测。
        return new AuthorizationDecision(true);
    }

    private static Set<String> scopeAuthorities(Authentication authentication) {
        Set<String> scopes = new HashSet<>();
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String value = authority.getAuthority();
            if (value != null && value.startsWith(SCOPE_PREFIX)) {
                scopes.add(value.substring(SCOPE_PREFIX.length()));
            }
        }
        return scopes;
    }

    private static boolean requiresWrite(String method) {
        return method != null
                && !("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method));
    }
}