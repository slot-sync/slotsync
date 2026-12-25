package top.bcw2.slotsync.cp.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/// 控制面持久化会话的语义（control-plane-v1.md §3）。
///
/// 会话现在是控制面库里的行：两个 SessionService 共享同一个库即代表两个 gateway 实例，
/// 身份靠 HttpOnly Cookie 里的随机 token 恢复，库里只存它的 SHA-256。
/// 这些用例守住「跨实例认得出」「过期/踢出即失效」「只影响该用户」「角色每次从库读取」几条。
class SessionServiceTest {

    private static final Duration TIMEOUT = Duration.ofDays(30);

    private final InMemoryJdbc jdbc = new InMemoryJdbc();

    private final SessionService sessions = new SessionService(this.jdbc, TIMEOUT, true);

    @Test
    void trackingStoresOnlyAHashedTokenAndIssuesAHardenedCookie() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("User-Agent", "curl");
        MockHttpServletResponse response = new MockHttpServletResponse();

        this.sessions.track(request, response, "user-1");

        String token = tokenFrom(response);
        assertThat(token).hasSizeGreaterThan(20);
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
                .contains(SessionService.COOKIE_NAME + "=" + token)
                .contains("HttpOnly")
                .contains("Secure")
                .contains("SameSite=Lax")
                .contains("Path=/")
                .contains("Max-Age=2592000");
        assertThat(this.jdbc.sessions).containsOnlyKeys(sha256(token));
        SessionRow stored = this.jdbc.sessions.get(sha256(token));
        assertThat(stored.userId).isEqualTo("user-1");
        assertThat(stored.userAgent).isEqualTo("curl");
        assertThat(stored.expiresAt).isAfter(stored.createdAt);

        List<SessionService.SessionInfo> list = this.sessions.list("user-1");
        assertThat(list).singleElement().satisfies(info -> {
            assertThat(info.id()).isEqualTo(sha256(token));
            assertThat(info.userAgent()).isEqualTo("curl");
            assertThat(info.createdAt()).isNotBlank();
            assertThat(info.lastUsedAt()).isNotBlank();
        });
    }

    @Test
    void aSessionCreatedOnOneInstanceIsRecognisedAndRevokableOnAnother() {
        String token = track("user-1");
        SessionService other = new SessionService(this.jdbc, TIMEOUT, true);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, token));
        MockHttpServletResponse response = new MockHttpServletResponse();

        SessionService.Resolution resolved = other.resolve(request, response, null);

        assertThat(resolved.invalidToken()).isFalse();
        assertThat(resolved.authentication()).isNotNull();
        assertThat(resolved.authentication().getName()).isEqualTo("user-1");
        assertThat(authorityNames(resolved.authentication())).containsExactly("ROLE_USER");
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).contains(SessionService.COOKIE_NAME + "=" + token);
        assertThat(other.list("user-1")).hasSize(1);

        // 在另一个实例上踢掉它，原实例下一次请求立刻不认这个 Cookie。
        assertThat(other.revoke("user-1", sha256(token))).isTrue();
        SessionService.Resolution afterRevoke = this.sessions.resolve(request, new MockHttpServletResponse(), null);
        assertThat(afterRevoke.invalidToken()).isTrue();
        assertThat(afterRevoke.authentication()).isNull();
    }

    @Test
    void revokingAnotherUsersSessionIsRefused() {
        String token = track("user-1");

        assertThat(this.sessions.revoke("user-2", sha256(token))).isFalse();
        assertThat(this.jdbc.sessions).hasSize(1);
        assertThat(this.sessions.revoke("user-1", sha256(token))).isTrue();
        assertThat(this.jdbc.sessions).isEmpty();
    }

    @Test
    void revokingAllSessionsOnlyAffectsThatUser() {
        String mine = track("user-1");
        String other = track("user-2");

        this.sessions.revokeAll("user-1");

        assertThat(this.sessions.list("user-1")).isEmpty();
        assertThat(this.sessions.list("user-2")).hasSize(1);
        assertThat(this.jdbc.sessions).containsOnlyKeys(sha256(other));
        assertThat(this.jdbc.sessions).doesNotContainKey(sha256(mine));
    }

    @Test
    void anExpiredSessionIsRejectedAndItsRowIsDeleted() {
        String token = track("user-1");
        this.jdbc.sessions.get(sha256(token)).expiresAt = Instant.now().minusSeconds(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, token));

        SessionService.Resolution resolution = this.sessions.resolve(request, new MockHttpServletResponse(), null);

        assertThat(resolution.invalidToken()).isTrue();
        assertThat(resolution.authentication()).isNull();
        assertThat(this.jdbc.sessions).isEmpty();
        assertThat(this.sessions.list("user-1")).isEmpty();
    }

    @Test
    void cleanupExpiredDeletesOnlyExpiredRows() {
        String active = track("user-1");
        String expired = track("user-2");
        this.jdbc.sessions.get(sha256(expired)).expiresAt = Instant.now().minusSeconds(1);

        assertThat(this.sessions.cleanupExpired()).isEqualTo(1);

        assertThat(this.jdbc.sessions).containsOnlyKeys(sha256(active));
    }

    @Test
    void touchSlidesTheExpiryAndRenewsTheCookieForTheOwningUserOnly() {
        String token = track("user-1");
        SessionRow stored = this.jdbc.sessions.get(sha256(token));
        Instant oldLastUsed = Instant.now().minusSeconds(3600);
        stored.lastUsedAt = oldLastUsed;
        stored.expiresAt = Instant.now().plusSeconds(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, token));
        MockHttpServletResponse response = new MockHttpServletResponse();

        this.sessions.touch(request, response, "user-1");

        assertThat(stored.lastUsedAt).isAfter(oldLastUsed);
        assertThat(stored.expiresAt).isAfter(Instant.now().plus(TIMEOUT).minusSeconds(5));
        assertThat(tokenFrom(response)).isEqualTo(token);

        MockHttpServletResponse foreignResponse = new MockHttpServletResponse();
        this.sessions.touch(request, foreignResponse, "user-2");
        assertThat(foreignResponse.getHeader(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    void resolveAdoptsAnExistingAuthenticationAndUsesTheDatabaseRole() {
        this.jdbc.admins.put("user-1", true);
        Authentication existing = UsernamePasswordAuthenticationToken.authenticated("user-1", null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        SessionService.Resolution resolution = this.sessions.resolve(request, response, existing);

        assertThat(resolution.invalidToken()).isFalse();
        assertThat(resolution.authentication()).isNotSameAs(existing);
        assertThat(resolution.authentication().getName()).isEqualTo("user-1");
        assertThat(authorityNames(resolution.authentication())).containsExactly("ROLE_USER", "ROLE_ADMIN");
        String token = tokenFrom(response);
        assertThat(this.jdbc.sessions).containsOnlyKeys(sha256(token));
    }

    @Test
    void resolveLeavesAUserThatIsNotInTheControlPlaneDatabaseAlone() {
        Authentication existing = UsernamePasswordAuthenticationToken.authenticated("ghost", null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        SessionService.Resolution resolution = this.sessions.resolve(request, response, existing);

        assertThat(resolution.authentication()).isSameAs(existing);
        assertThat(resolution.invalidToken()).isFalse();
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(this.jdbc.sessions).isEmpty();
    }

    @Test
    void theAdminRoleIsReadFromTheDatabaseOnEveryRequest() {
        String token = track("user-1");
        this.jdbc.admins.put("user-1", true);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, token));

        SessionService.Resolution promoted = this.sessions.resolve(request, new MockHttpServletResponse(), null);
        assertThat(authorityNames(promoted.authentication())).containsExactly("ROLE_USER", "ROLE_ADMIN");

        // 降级要立刻生效：不能因为会话 Cookie 里缓存着 ROLE_ADMIN 就继续放行。
        this.jdbc.admins.put("user-1", false);
        MockHttpServletRequest again = new MockHttpServletRequest();
        again.setCookies(new Cookie(SessionService.COOKIE_NAME, token));
        SessionService.Resolution demoted = this.sessions.resolve(again, new MockHttpServletResponse(), null);
        assertThat(authorityNames(demoted.authentication())).containsExactly("ROLE_USER");
    }

    @Test
    void invalidateCurrentDeletesTheRowClearsTheCookieAndInvalidatesTheLocalHttpSession() {
        String token = track("user-1");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, token));
        MockHttpSession httpSession = new MockHttpSession();
        request.setSession(httpSession);
        MockHttpServletResponse response = new MockHttpServletResponse();

        this.sessions.invalidateCurrent(request, response);

        assertThat(this.jdbc.sessions).isEmpty();
        assertThat(httpSession.isInvalid()).isTrue();
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
                .contains(SessionService.COOKIE_NAME + "=")
                .contains("Max-Age=0");
    }

    @Test
    void trackingAgainRotatesThePreviousCookie() {
        String first = track("user-1");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie(SessionService.COOKIE_NAME, first));
        MockHttpServletResponse response = new MockHttpServletResponse();

        this.sessions.track(request, response, "user-1");

        String second = tokenFrom(response);
        assertThat(second).isNotEqualTo(first);
        assertThat(this.jdbc.sessions).containsOnlyKeys(sha256(second));
    }

    @Test
    void theUserAgentIsTrimmedTo512Characters() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("User-Agent", "x".repeat(600));
        MockHttpServletResponse response = new MockHttpServletResponse();

        this.sessions.track(request, response, "user-1");

        assertThat(this.sessions.list("user-1").get(0).userAgent()).hasSize(512);
    }

    private String track(String userId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("User-Agent", "test-agent");
        MockHttpServletResponse response = new MockHttpServletResponse();
        this.sessions.track(request, response, userId);
        return tokenFrom(response);
    }

    private static String tokenFrom(MockHttpServletResponse response) {
        String header = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(header).as("Set-Cookie header").isNotNull();
        String prefix = SessionService.COOKIE_NAME + "=";
        int start = header.indexOf(prefix);
        assertThat(start).as("cookie %s in %s", prefix, header).isGreaterThanOrEqualTo(0);
        start += prefix.length();
        int end = header.indexOf(';', start);
        return end < 0 ? header.substring(start) : header.substring(start, end);
    }

    private static List<String> authorityNames(Authentication authentication) {
        return authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    }

    private static String sha256(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /// 只实现 SessionService 用到的几条 SQL 的内存版控制面库，让测试不依赖真实 MySQL。
    private static final class InMemoryJdbc extends JdbcTemplate {

        private final Map<String, SessionRow> sessions = new LinkedHashMap<>();

        private final Map<String, Boolean> admins = new HashMap<>();

        @Override
        public int update(String sql, Object... args) {
            if (sql.equals("DELETE FROM web_session WHERE id = ? AND user_id = ?")) {
                SessionRow row = this.sessions.get((String) args[0]);
                if (row != null && row.userId.equals(args[1])) {
                    this.sessions.remove(row.id);
                    return 1;
                }
                return 0;
            }
            if (sql.equals("DELETE FROM web_session WHERE user_id = ?")) {
                int before = this.sessions.size();
                this.sessions.values().removeIf(row -> row.userId.equals(args[0]));
                return before - this.sessions.size();
            }
            if (sql.equals("DELETE FROM web_session WHERE id = ?")) {
                return this.sessions.remove((String) args[0]) != null ? 1 : 0;
            }
            if (sql.equals("DELETE FROM web_session WHERE expires_at <= ?")) {
                Instant now = instant(args[0]);
                int before = this.sessions.size();
                this.sessions.values().removeIf(row -> !row.expiresAt.isAfter(now));
                return before - this.sessions.size();
            }
            if (sql.startsWith("INSERT INTO web_session ")) {
                SessionRow row = new SessionRow();
                row.id = (String) args[0];
                row.userId = (String) args[1];
                row.createdAt = instant(args[2]);
                row.lastUsedAt = instant(args[3]);
                row.expiresAt = instant(args[4]);
                row.userAgent = (String) args[5];
                this.sessions.put(row.id, row);
                return 1;
            }
            if (sql.equals("UPDATE web_session SET last_used_at = ?, expires_at = ? "
                    + "WHERE id = ? AND user_id = ? AND expires_at > ?")) {
                SessionRow row = this.sessions.get((String) args[2]);
                if (row == null || !row.userId.equals(args[3]) || !row.expiresAt.isAfter(instant(args[4]))) {
                    return 0;
                }
                row.lastUsedAt = instant(args[0]);
                row.expiresAt = instant(args[1]);
                return 1;
            }
            if (sql.equals("UPDATE web_session SET last_used_at = ?, expires_at = ? WHERE id = ?")) {
                SessionRow row = this.sessions.get((String) args[2]);
                if (row == null) {
                    return 0;
                }
                row.lastUsedAt = instant(args[0]);
                row.expiresAt = instant(args[1]);
                return 1;
            }
            throw new IllegalArgumentException("unexpected update: " + sql);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            try {
                List<T> rows = new ArrayList<>();
                if (sql.equals("SELECT is_admin FROM app_user WHERE id = ?")) {
                    Boolean admin = this.admins.get((String) args[0]);
                    if (admin != null) {
                        ResultSet rs = Mockito.mock(ResultSet.class);
                        Mockito.when(rs.getBoolean(1)).thenReturn(admin);
                        rows.add(rowMapper.mapRow(rs, 0));
                    }
                    return rows;
                }
                if (sql.contains("WHERE s.user_id = ? AND s.expires_at > ?")) {
                    String userId = (String) args[0];
                    Instant now = instant(args[1]);
                    for (SessionRow row : this.sessions.values()) {
                        if (row.userId.equals(userId) && row.expiresAt.isAfter(now)) {
                            rows.add(rowMapper.mapRow(resultSet(row), rows.size()));
                        }
                    }
                    return rows;
                }
                if (sql.contains("WHERE s.id = ?")) {
                    SessionRow row = this.sessions.get((String) args[0]);
                    if (row != null) {
                        rows.add(rowMapper.mapRow(resultSet(row), 0));
                    }
                    return rows;
                }
                throw new IllegalArgumentException("unexpected query: " + sql);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        private ResultSet resultSet(SessionRow row) throws Exception {
            ResultSet rs = Mockito.mock(ResultSet.class);
            Mockito.when(rs.getString("id")).thenReturn(row.id);
            Mockito.when(rs.getString("user_id")).thenReturn(row.userId);
            Mockito.when(rs.getTimestamp("created_at")).thenReturn(Timestamp.from(row.createdAt));
            Mockito.when(rs.getTimestamp("last_used_at")).thenReturn(Timestamp.from(row.lastUsedAt));
            Mockito.when(rs.getTimestamp("expires_at")).thenReturn(Timestamp.from(row.expiresAt));
            Mockito.when(rs.getString("user_agent")).thenReturn(row.userAgent);
            Mockito.when(rs.getBoolean("is_admin")).thenReturn(this.admins.getOrDefault(row.userId, false));
            return rs;
        }

        private static Instant instant(Object value) {
            if (value instanceof Timestamp timestamp) {
                return timestamp.toInstant();
            }
            if (value instanceof Instant instant) {
                return instant;
            }
            throw new IllegalArgumentException("not a timestamp: " + value);
        }
    }

    private static final class SessionRow {
        private String id;
        private String userId;
        private Instant createdAt;
        private Instant lastUsedAt;
        private Instant expiresAt;
        private String userAgent;
    }
}
