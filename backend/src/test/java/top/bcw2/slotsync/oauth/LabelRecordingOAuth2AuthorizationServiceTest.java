package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/// 设备标识的采集点：只有「保存一条带 access token 的授权」才等于 token 端点发 token 的那一刻。
class LabelRecordingOAuth2AuthorizationServiceTest {

    private static final String UA_CLI =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CLI/0.1.0";

    private final TokenLabelRecorder labels = mock(TokenLabelRecorder.class);

    private final OAuth2AuthorizationService delegate = mock(OAuth2AuthorizationService.class);

    private final LabelRecordingOAuth2AuthorizationService service =
            new LabelRecordingOAuth2AuthorizationService(this.delegate, this.labels);

    private static RegisteredClient client() {
        return RegisteredClient.withId("client-row-1")
                .clientId("cid-1")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://cli.example/cb")
                .build();
    }

    private static OAuth2Authorization authorizationWithAccessToken() {
        Instant issuedAt = Instant.parse("2026-12-12T10:00:00Z");
        OAuth2AccessToken accessToken = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "at-1",
                issuedAt, issuedAt.plusSeconds(3600));
        return OAuth2Authorization.withRegisteredClient(client())
                .id("auth-1")
                .principalName("user-1")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .accessToken(accessToken)
                .build();
    }

    private static OAuth2Authorization authorizationRequest() {
        return OAuth2Authorization.withRegisteredClient(client())
                .id("auth-2")
                .principalName("user-1")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .build();
    }

    private static void requestWithUserAgent(String userAgent) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (userAgent != null) {
            request.addHeader(HttpHeaders.USER_AGENT, userAgent);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearRequestContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void recordsTheUserAgentWhenAnAccessTokenIsSaved() {
        requestWithUserAgent(UA_CLI);

        this.service.save(authorizationWithAccessToken());

        verify(this.labels).record(eq("auth-1"), eq(UA_CLI), any());
    }

    /// 授权请求（`/oauth2/authorize` 中途保存）没有 access token，不能记成设备标识。
    @Test
    void doesNotRecordAnAuthorizationRequest() {
        requestWithUserAgent(UA_CLI);

        this.service.save(authorizationRequest());

        verify(this.labels, never()).record(any(), any(), any());
    }

    @Test
    void doesNotRecordWithoutAUserAgent() {
        requestWithUserAgent(null);

        this.service.save(authorizationWithAccessToken());

        verify(this.labels, never()).record(any(), any(), any());
    }

    /// 刷新时同一条授权再保存一次 → 用新请求的 UA 重新冻结。
    @Test
    void refreezesOnRefresh() {
        String refreshedUa = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_0) CLI/0.2.0";

        requestWithUserAgent(UA_CLI);
        this.service.save(authorizationWithAccessToken());
        requestWithUserAgent(refreshedUa);
        this.service.save(authorizationWithAccessToken());

        verify(this.labels).record(eq("auth-1"), eq(UA_CLI), any());
        verify(this.labels).record(eq("auth-1"), eq(refreshedUa), any());
    }

    @Test
    void delegatesReadsToTheWrappedService() {
        OAuth2Authorization stored = authorizationWithAccessToken();
        when(this.delegate.findById("auth-1")).thenReturn(stored);
        when(this.delegate.findByToken("at-1", OAuth2TokenType.ACCESS_TOKEN)).thenReturn(stored);

        assertThat(this.service.findById("auth-1")).isSameAs(stored);
        assertThat(this.service.findByToken("at-1", OAuth2TokenType.ACCESS_TOKEN)).isSameAs(stored);
        this.service.remove(stored);
        verify(this.delegate).remove(stored);
    }
}
