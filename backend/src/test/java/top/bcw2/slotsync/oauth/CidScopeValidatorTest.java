package top.bcw2.slotsync.oauth;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 授权请求 scope 校验：cid 权限点与 OIDC 的 openid 均应被接受，其余仍拒绝。
 */
class CidScopeValidatorTest {

    private static final String CLIENT_ID = "probe-client";

    private static final String REDIRECT_URI = "http://127.0.0.1:5173/oauth/callback";

    private static final String AUTHORIZATION_URI = "https://issuer.example/oauth2/authorize";

    @Test
    void acceptsOpenidAsOnlyScope() {
        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("openid"))))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptsOpenidAlongsideCidScope() {
        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("openid", "client:foo:read"))))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsUnknownScope() {
        assertThatThrownBy(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("openid", "not-a-scope"))))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class)
                .satisfies(ex -> assertThat(((OAuth2AuthorizationCodeRequestAuthenticationException) ex)
                        .getError().getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_SCOPE));
    }

    @Test
    void rejectsEmptyScopes() {
        assertThatThrownBy(() -> CidScopeValidator.INSTANCE.accept(context(Set.of())))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class)
                .satisfies(ex -> assertThat(((OAuth2AuthorizationCodeRequestAuthenticationException) ex)
                        .getError().getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_SCOPE));
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationContext context(Set<String> scopes) {
        return OAuth2AuthorizationCodeRequestAuthenticationContext.with(token(scopes))
                .registeredClient(registeredClient())
                .build();
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationToken token(Set<String> scopes) {
        return new OAuth2AuthorizationCodeRequestAuthenticationToken(AUTHORIZATION_URI, CLIENT_ID,
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()), REDIRECT_URI, "state", scopes,
                Map.of());
    }

    private static RegisteredClient registeredClient() {
        return RegisteredClient.withId("probe")
                .clientId(CLIENT_ID)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT_URI)
                .build();
    }
}