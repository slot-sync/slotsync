package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/// 授权确认阶段保存 authorization 时，已有行里 `refresh_token_value` 可能是 NULL
/// （授权请求还没走到发 token 那一步）。`JdbcOperations.query` 会把 NULL 列值包成一个
/// 含 null 元素的列表返回，随后 `stream().findFirst()` 内部用 `Optional.of(null)` 直接 NPE。
class RotatingJdbcOAuth2AuthorizationServiceTest {

    private static final String AUTH_ID = "auth-1";

    private static RegisteredClient client() {
        return RegisteredClient.withId("client-row-1")
                .clientId("cid-1")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://example.org/callback")
                .build();
    }

    private static OAuth2Authorization authorization(String refreshTokenValue) {
        OAuth2Authorization.Builder builder = OAuth2Authorization.withRegisteredClient(client())
                .id(AUTH_ID)
                .principalName("user-1")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE);
        if (refreshTokenValue != null) {
            builder.refreshToken(new OAuth2RefreshToken(refreshTokenValue, Instant.now()));
        }
        return builder.build();
    }

    private static RotatingJdbcOAuth2AuthorizationService service(JdbcTemplate jdbc) {
        // 父类 save 会先 findById：LOAD_AUTHORIZATION_SQL + 过滤器 → 行不存在（空列表），
        // 于是走 insertAuthorization；insert 的 update 在 mock 上默认 no-op。
        when(jdbc.query(anyString(), any(PreparedStatementSetter.class),
                ArgumentMatchers.<RowMapper<Object>>any())).thenReturn(List.of());
        return new RotatingJdbcOAuth2AuthorizationService(jdbc, mock(RegisteredClientRepository.class));
    }

    private static void stubPreviousRefreshToken(JdbcTemplate jdbc, List<String> result) {
        when(jdbc.query(eq(RotatingJdbcOAuth2AuthorizationService.SELECT_REFRESH_TOKEN_VALUE),
                ArgumentMatchers.<RowMapper<String>>any(), eq(AUTH_ID))).thenReturn(result);
    }

    /// 回归：旧 `refresh_token_value` 为 NULL 时保存不得抛 NPE，也不记轮换。
    @Test
    void savingWithANullPreviousRefreshTokenDoesNotThrow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubPreviousRefreshToken(jdbc, Collections.singletonList(null));

        assertThatCode(() -> service(jdbc).save(authorization("new-refresh-token")))
                .doesNotThrowAnyException();
        verify(jdbc, never()).update(eq(RotatingJdbcOAuth2AuthorizationService.RECORD_ROTATION),
                any(), any(), any());
    }

    /// 行还不存在（授权请求首次保存）时查询返回空列表，同样不得抛。
    @Test
    void savingWithoutAnExistingRowDoesNotThrow() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubPreviousRefreshToken(jdbc, List.of());

        assertThatCode(() -> service(jdbc).save(authorization(null)))
                .doesNotThrowAnyException();
        verify(jdbc, never()).update(eq(RotatingJdbcOAuth2AuthorizationService.RECORD_ROTATION),
                any(), any(), any());
    }

    /// 旧 refresh token 非空且被换掉 → 记录轮换（旧值的哈希）。
    @Test
    void recordsRotationWhenTheRefreshTokenChanges() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        stubPreviousRefreshToken(jdbc, List.of("old-refresh-token"));

        service(jdbc).save(authorization("new-refresh-token"));

        verify(jdbc).update(eq(RotatingJdbcOAuth2AuthorizationService.RECORD_ROTATION),
                eq(HashedJdbcOAuth2AuthorizationService.hash("old-refresh-token")),
                eq(AUTH_ID), any());
    }
}
