package top.bcw2.slotsync.cp.session;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/// 已认证请求的会话心跳：刷新 last_used_at，并补登记框架直接建立的会话
/// （例如 formLogin 成功后的 /login 请求没有经过控制面登录端点）。
public final class SessionTouchFilter extends OncePerRequestFilter {

    private final SessionService sessions;

    public SessionTouchFilter(SessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            this.sessions.touch(request, authentication.getName());
        }
        chain.doFilter(request, response);
    }
}