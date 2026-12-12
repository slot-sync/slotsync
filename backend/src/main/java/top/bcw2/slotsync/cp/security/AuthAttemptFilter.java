package top.bcw2.slotsync.cp.security;

import java.io.IOException;
import java.util.Map;

import tools.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/// 认证尝试的前置闸门：按来源 IP 限流，并把 401 记成一次失败。
///
/// 只挂在控制面链、只匹配登录端点。放在控制器之前而不是每个 controller 里重复调用，
/// 是为了让两个登录入口（密码、passkey）共享同一份计数——passkey 登录同样属于
/// 「认证尝试」，攻击者不该因为换了个登录方式就重新获得配额。
///
/// 判定方式：请求前查窗口内失败数；请求后若响应是 401 则计一次。423 不计（已经被限了）。
public final class AuthAttemptFilter extends OncePerRequestFilter {

    private static final String LOGIN_PATH = "/cp/v1/account/login";

    private static final String PASSKEY_LOGIN_PREFIX = "/cp/v1/account/passkey/login/";

    private final IpAttemptLimiter limiter;

    private final AuthHardeningProperties properties;

    private final ObjectMapper objectMapper;

    public AuthAttemptFilter(IpAttemptLimiter limiter, AuthHardeningProperties properties,
            ObjectMapper objectMapper) {
        this.limiter = limiter;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        return !path.equals(LOGIN_PATH) && !path.startsWith(PASSKEY_LOGIN_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String clientIp = ClientAddresses.of(request, this.properties);
        if (this.limiter.isBlocked(clientIp)) {
            writeThrottled(response);
            return;
        }
        chain.doFilter(request, response);
        if (response.getStatus() == HttpServletResponse.SC_UNAUTHORIZED) {
            this.limiter.recordFailure(clientIp);
        }
    }

    /// IP 维度的上限用 429（这是「源头打太猛」），账号维度的锁定用 423
    /// `login_locked`（这是「这个账号被锁」）——两者对客户端是不同处置。
    private void writeThrottled(HttpServletResponse response) throws IOException {
        response.setStatus(429);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        this.objectMapper.writeValue(response.getOutputStream(), Map.of(
                "error", "too_many_requests",
                "message", "too many failed authentication attempts from this address; retry later"));
    }
}