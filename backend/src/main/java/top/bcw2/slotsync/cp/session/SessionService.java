package top.bcw2.slotsync.cp.session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;

import top.bcw2.slotsync.common.Timestamps;

/// 控制面持久化 WebUI 会话台账（控制面库为唯一事实来源）。
///
/// 会话身份放在独立的 HttpOnly Cookie 里，数据库只存 token 的 SHA-256，
/// 这样多个 gateway 实例共享同一套登录态，也支持按用户 / 单条踢出与重启保活。
/// Servlet 容器自己的 HttpSession 只用于承载同一次认证流程中的临时状态
/// （例如 CSRF / 请求缓存）；只要 Cookie 对应的行被删掉，任何实例上的旧上下文
/// 都会被 [SessionTouchFilter] 清掉，因此踢出在下一次请求即生效，而不必等容器会话过期。
@Component
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /// 会话 Cookie 名。故意不用 JSESSIONID：它由容器管理，无法跨实例共享。
    public static final String COOKIE_NAME = "SLOTSYNC_SESSION";

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String COLUMNS = "s.id, s.user_id, s.created_at, s.last_used_at, s.expires_at, s.user_agent, "
            + "COALESCE(u.is_admin, FALSE) AS is_admin";

    private final JdbcTemplate jdbc;

    private final Duration timeout;

    private final boolean secureCookie;

    public SessionService(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc,
            @Value("${server.servlet.session.timeout:30d}") Duration timeout,
            @Value("${server.servlet.session.cookie.secure:true}") boolean secureCookie) {
        this.jdbc = jdbc;
        this.timeout = timeout;
        this.secureCookie = secureCookie;
    }

    /// 认证成功后登记会话：轮换掉请求里可能带着的旧 token（防会话固定），写入新行并下发 Cookie。
    public void track(HttpServletRequest request, HttpServletResponse response, String userId) {
        String previous = readToken(request);
        if (previous != null) {
            this.jdbc.update("DELETE FROM web_session WHERE id = ?", hash(previous));
        }
        Instant now = Instant.now();
        String token = newToken();
        String userAgent = trimUserAgent(request.getHeader("User-Agent"));
        this.jdbc.update("INSERT INTO web_session (id, user_id, created_at, last_used_at, expires_at, user_agent) "
                + "VALUES (?, ?, ?, ?, ?, ?)", hash(token), userId, Timestamp.from(now), Timestamp.from(now),
                Timestamp.from(now.plus(this.timeout)), userAgent);
        writeCookie(response, token, this.timeout);
    }

    /// 已认证请求的心跳：刷新 last_used_at 并滑动续期。
    public void touch(HttpServletRequest request, HttpServletResponse response, String userId) {
        String token = readToken(request);
        if (token == null) {
            return;
        }
        Instant now = Instant.now();
        int updated = this.jdbc.update(
                "UPDATE web_session SET last_used_at = ?, expires_at = ? WHERE id = ? AND user_id = ? AND expires_at > ?",
                Timestamp.from(now), Timestamp.from(now.plus(this.timeout)), hash(token), userId, Timestamp.from(now));
        if (updated == 0) {
            return;
        }
        // 滑动续期：Cookie 的 Max-Age 也一并续上，浏览器才不会先于服务端把它丢掉。
        writeCookie(response, token, this.timeout);
    }

    public List<SessionInfo> list(String userId) {
        Instant now = Instant.now();
        List<Row> rows = this.jdbc.query(
                "SELECT " + COLUMNS + " FROM web_session s LEFT JOIN app_user u ON u.id = s.user_id "
                        + "WHERE s.user_id = ? AND s.expires_at > ? ORDER BY s.created_at ASC, s.id ASC",
                (rs, rowNum) -> mapRow(rs), userId, Timestamp.from(now));
        List<SessionInfo> result = new ArrayList<>(rows.size());
        for (Row row : rows) {
            result.add(new SessionInfo(row.id(), Timestamps.format(row.createdAt()),
                    Timestamps.format(row.lastUsedAt()), row.userAgent()));
        }
        return result;
    }

    /// 踢出指定会话；不存在或不属于该用户 → false（端点按 404 处理）。
    public boolean revoke(String userId, String sessionId) {
        return this.jdbc.update("DELETE FROM web_session WHERE id = ? AND user_id = ?", sessionId, userId) > 0;
    }

    /// 失效该用户全部会话（改密/注销/删 cid 的级联动作）。下一请求在任何实例上都会失效。
    public void revokeAll(String userId) {
        this.jdbc.update("DELETE FROM web_session WHERE user_id = ?", userId);
    }

    /// 退出当前会话：删掉当前 token 的行、让 Cookie 过期，并清掉本实例的 HttpSession。
    public void invalidateCurrent(HttpServletRequest request, HttpServletResponse response) {
        String token = readToken(request);
        if (token != null) {
            this.jdbc.update("DELETE FROM web_session WHERE id = ?", hash(token));
        }
        clearCookie(response);
        HttpSession session = request.getSession(false);
        if (session != null) {
            invalidateQuietly(session);
        }
    }

    /// 删除已过期会话行（定时任务调用；返回删除行数，主要供测试/日志）。
    @Scheduled(fixedDelayString = "${slotsync.cp.session.cleanup-interval-ms:300000}",
            initialDelayString = "${slotsync.cp.session.cleanup-initial-delay-ms:60000}")
    public int cleanupExpired() {
        int deleted = this.jdbc.update("DELETE FROM web_session WHERE expires_at <= ?", Timestamp.from(Instant.now()));
        if (deleted > 0) {
            log.info("Removed {} expired WebUI session(s)", deleted);
        }
        return deleted;
    }

    /// 用持久化会话恢复认证上下文（[SessionTouchFilter] 调用）。
    ///
    /// - Cookie 命中有效行 → 以库里的 user_id / 角色为准重新构造认证，忽略本实例旧 HttpSession 里的身份；
    /// - Cookie 存在但行不存在或已过期 → `invalidToken=true`，调用方必须清掉本地上下文，绝不回退到旧会话；
    /// - 请求没有 Cookie 但本实例已有认证（表单登录 / passkey 流程中，或使用 HttpSession 的旧客户端）→
    ///   落库补发 Cookie（adopt），保持既有流程与测试可用。
    public Resolution resolve(HttpServletRequest request, HttpServletResponse response, Authentication existing) {
        String token = readToken(request);
        if (token != null) {
            Row row = findByToken(token);
            if (row == null || !row.expiresAt().isAfter(Instant.now())) {
                if (row != null) {
                    this.jdbc.update("DELETE FROM web_session WHERE id = ?", row.id());
                }
                return new Resolution(null, true);
            }
            Instant now = Instant.now();
            this.jdbc.update("UPDATE web_session SET last_used_at = ?, expires_at = ? WHERE id = ?",
                    Timestamp.from(now), Timestamp.from(now.plus(this.timeout)), row.id());
            writeCookie(response, token, this.timeout);
            return new Resolution(authentication(row.userId(), row.admin()), false);
        }
        if (existing != null && existing.isAuthenticated() && !(existing instanceof AnonymousAuthenticationToken)) {
            String userId = existing.getName();
            Boolean admin = adminFlag(userId);
            if (admin == null) {
                // 不是控制面库里的用户（例如测试里的 mock 用户）：原样放行。
                return new Resolution(existing, false);
            }
            track(request, response, userId);
            return new Resolution(authentication(userId, admin), false);
        }
        return new Resolution(null, false);
    }

    /// 控制面账号权限：所有登录用户拥有 ROLE_USER，管理员另带 ROLE_ADMIN。
    public List<GrantedAuthority> authorities(String userId) {
        List<GrantedAuthority> authorities = new ArrayList<>(2);
        authorities.add(new SimpleGrantedAuthority("ROLE_USER"));
        if (Boolean.TRUE.equals(adminFlag(userId))) {
            authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        }
        return List.copyOf(authorities);
    }

    public boolean isAdmin(String userId) {
        return Boolean.TRUE.equals(adminFlag(userId));
    }

    /// 返回 null 表示账号不存在；否则返回是否管理员。
    private Boolean adminFlag(String userId) {
        List<Boolean> flags = this.jdbc.query("SELECT is_admin FROM app_user WHERE id = ?",
                (rs, rowNum) -> rs.getBoolean(1), userId);
        return flags.isEmpty() ? null : flags.get(0);
    }

    private static Authentication authentication(String userId, boolean admin) {
        List<GrantedAuthority> authorities = admin
                ? List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_ADMIN"))
                : List.of(new SimpleGrantedAuthority("ROLE_USER"));
        return UsernamePasswordAuthenticationToken.authenticated(userId, null, authorities);
    }

    private Row findByToken(String token) {
        List<Row> rows = this.jdbc.query(
                "SELECT " + COLUMNS + " FROM web_session s LEFT JOIN app_user u ON u.id = s.user_id WHERE s.id = ?",
                (rs, rowNum) -> mapRow(rs), hash(token));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Row mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getString("id"), rs.getString("user_id"), timestamp(rs, "created_at"),
                timestamp(rs, "last_used_at"), timestamp(rs, "expires_at"), rs.getString("user_agent"),
                rs.getBoolean("is_admin"));
    }

    private static Instant timestamp(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static String readToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private void writeCookie(HttpServletResponse response, String token, Duration maxAge) {
        ResponseCookie cookie = ResponseCookie.from(COOKIE_NAME, token)
                .httpOnly(true)
                .secure(this.secureCookie)
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearCookie(HttpServletResponse response) {
        writeCookie(response, "", Duration.ZERO);
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static void invalidateQuietly(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyInvalidated) {
            // 会话已经失效：幂等
        }
    }

    private static String trimUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return null;
        }
        return userAgent.length() > 512 ? userAgent.substring(0, 512) : userAgent;
    }

    /// 控制面展示用会话视图（不暴露会话凭据）。
    public record SessionInfo(String id, String createdAt, String lastUsedAt, String userAgent) {
    }

    /// 恢复结果：`invalidToken` 为真表示请求带着已失效的会话 Cookie。
    public record Resolution(Authentication authentication, boolean invalidToken) {
    }

    private record Row(String id, String userId, Instant createdAt, Instant lastUsedAt, Instant expiresAt,
            String userAgent, boolean admin) {
    }
}
