package top.bcw2.slotsync.cp.session;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/// 持久化会话的恢复与心跳过滤器。
///
/// 必须排在 `SecurityContextHolderFilter` 之后：先把 Cookie 对应的会话从控制面库
/// 恢复成认证上下文（带 ROLE_USER / ROLE_ADMIN），再让后续的授权过滤器读取。
/// 只要库里的会话行被删掉，带着旧 Cookie 的请求在任何实例上都会立即失去身份；
/// 本实例容器里残余的 HttpSession 也会被顺手清掉，避免它被再次当成登录态。
public final class SessionTouchFilter extends OncePerRequestFilter {

    private final SessionService sessions;

    public SessionTouchFilter(SessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication existing = SecurityContextHolder.getContext().getAuthentication();
        SessionService.Resolution resolved = this.sessions.resolve(request, response, existing);
        if (resolved.invalidToken()) {
            SecurityContextHolder.clearContext();
            HttpSession session = request.getSession(false);
            if (session != null) {
                try {
                    session.invalidate();
                } catch (IllegalStateException alreadyInvalidated) {
                    // 已经失效：幂等
                }
            }
        } else if (resolved.authentication() != null && resolved.authentication() != existing) {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(resolved.authentication());
            SecurityContextHolder.setContext(context);
        }
        chain.doFilter(request, response);
    }
}
