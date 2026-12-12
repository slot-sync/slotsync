package top.bcw2.slotsync.cp.security;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.web.filter.OncePerRequestFilter;

import top.bcw2.slotsync.cp.account.UserRepository;

/// 待验证账号的资源请求闸门：`email_verification_required`。
///
/// 边界（issue 的验收 #3）——待验证账号**能**登录、能走完授权码流程并换到 token，
/// 但**不能**读资源。所以这里放行的是「拿凭证」与「自助恢复」的一小组路径，
/// 其余控制面/数据面请求一律 403 专用错误码（不是 401，也不是 scope 相关的 403）。
///
/// 豁免清单就是需求里点名的「login、registration、account deletion」，外加
/// 自助恢复与 agent 入口（否则待验证账号无法自助脱困）、以及管理端（由 operator
/// 令牌自理）。OAuth 框架端点 `POST /oauth2/*` 也在这里：授权码与令牌换发发生在
/// 账号被标记 pending 的同一身份上，若在此拦截，待验证账号就永远拿不到 token。
public final class EmailVerificationGate extends OncePerRequestFilter {

    private static final String ACCOUNT_PATH = "/cp/v1/account";

    private static final String LOGIN_PATH = ACCOUNT_PATH + "/login";

    private static final String REGISTER_PATH = ACCOUNT_PATH + "/register";

    private static final String PASSKEY_LOGIN_PREFIX = ACCOUNT_PATH + "/passkey/login/";

    private static final String VERIFY_EMAIL_PREFIX = ACCOUNT_PATH + "/verify-email";

    private static final String PASSWORD_RESET_PREFIX = ACCOUNT_PATH + "/password-reset/";

    private static final String EMAIL_CHANGE_CONFIRM = ACCOUNT_PATH + "/email-change/confirm";

    private static final String MANAGEMENT_PREFIX = "/cp/v1/management/";

    private final UserRepository users;

    private final AuthHardeningProperties properties;

    private final ObjectMapper objectMapper;

    public EmailVerificationGate(UserRepository users, AuthHardeningProperties properties,
            ObjectMapper objectMapper) {
        this.users = users;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!this.properties.isEmailVerificationRequired() || isExempt(request)) {
            chain.doFilter(request, response);
            return;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            // 未认证：交给既有入口点（401 / 跳登录页），这里不改变语义。
            chain.doFilter(request, response);
            return;
        }
        String userId = resolveUserId(authentication);
        Optional<Boolean> verified = userId == null ? Optional.empty() : this.users.findEmailVerified(userId);
        if (verified.isEmpty() || verified.get()) {
            // 账号已不存在（交给下游 401）或已验证（放行）。
            chain.doFilter(request, response);
            return;
        }
        writePending(response);
    }

    /// 待验证身份可能来自 session（principal name = user_id），也可能来自 opaque access
    /// token（OAuth2AuthenticationToken 的 sub 才是 user_id）。
    private static String resolveUserId(Authentication authentication) {
        if (authentication.getPrincipal() instanceof OAuth2AuthenticatedPrincipal principal) {
            Object sub = principal.getAttributes().get("sub");
            if (sub instanceof String value && !value.isBlank()) {
                return value;
            }
        }
        return authentication.getName();
    }

    private static boolean isExempt(HttpServletRequest request) {
        String method = request.getMethod();
        String path = request.getRequestURI();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return true;
        }
        if (path.startsWith("/oauth2/") || path.startsWith(MANAGEMENT_PREFIX)) {
            return true;
        }
        if (path.equals(LOGIN_PATH) || path.equals(REGISTER_PATH)) {
            return true;
        }
        if (path.startsWith(PASSKEY_LOGIN_PREFIX) || path.startsWith(VERIFY_EMAIL_PREFIX)) {
            return true;
        }
        if (path.startsWith(PASSWORD_RESET_PREFIX) || path.equals(EMAIL_CHANGE_CONFIRM)) {
            return true;
        }
        // 账号删除：待验证账号也要能删掉自己（注册信发不出去时的退出通道）。
        return "DELETE".equalsIgnoreCase(method) && path.equals(ACCOUNT_PATH);
    }

    private void writePending(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        this.objectMapper.writeValue(response.getOutputStream(), Map.of(
                "error", "email_verification_required",
                "message", "verify your email address to use this account"));
    }
}