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
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;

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

    /// 动态注册的 client 声明了 scope 模板 → 模板外的 cid/动作一律拒绝（issue #32）。
    @Test
    void enforcesTheClientScopeTemplate() {
        ClientSettings settings = ClientSettings.builder()
                .setting(ScopeTemplate.SETTING_KEY, "client:alpha:read")
                .build();

        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("client:alpha:read"), settings)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("client:alpha:write"), settings)))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class)
                .satisfies(ex -> assertThat(((OAuth2AuthorizationCodeRequestAuthenticationException) ex)
                        .getError().getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_SCOPE));
        assertThatThrownBy(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("client:beta:read"), settings)))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class);
    }

    /// openid 与 cid 权限点并存，模板只管 cid 权限点。
    @Test
    void openidIsNotConstrainedByTheTemplate() {
        ClientSettings settings = ClientSettings.builder()
                .setting(ScopeTemplate.SETTING_KEY, "client:alpha:read")
                .build();

        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("openid", "client:alpha:read"), settings)))
                .doesNotThrowAnyException();
    }

    /// 没有模板的 client（yaml 静态配置）维持原口径：只校验 scope 形态。
    @Test
    void clientsWithoutTemplateStayPermissive() {
        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("client:gamma:write"))))
                .doesNotThrowAnyException();
    }

    /// 动态注册时没传 scope 的 client（空模板）：任何 cid 权限点都拒绝，只剩 openid 可用。
    @Test
    void emptyTemplateRejectsEveryCidScope() {
        ClientSettings settings = ClientSettings.builder()
                .setting(ScopeTemplate.SETTING_KEY, "")
                .build();

        assertThatCode(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("openid"), settings)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> CidScopeValidator.INSTANCE.accept(context(Set.of("client:alpha:read"), settings)))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class)
                .satisfies(ex -> assertThat(((OAuth2AuthorizationCodeRequestAuthenticationException) ex)
                        .getError().getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_SCOPE));
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationContext context(Set<String> scopes) {
        return OAuth2AuthorizationCodeRequestAuthenticationContext.with(token(scopes))
                .registeredClient(registeredClient(null))
                .build();
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationContext context(Set<String> scopes,
            ClientSettings settings) {
        return OAuth2AuthorizationCodeRequestAuthenticationContext.with(token(scopes))
                .registeredClient(registeredClient(settings))
                .build();
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationToken token(Set<String> scopes) {
        return new OAuth2AuthorizationCodeRequestAuthenticationToken(AUTHORIZATION_URI, CLIENT_ID,
                new UsernamePasswordAuthenticationToken("alice", "n/a", List.of()), REDIRECT_URI, "state", scopes,
                Map.of());
    }

    private static RegisteredClient registeredClient(ClientSettings settings) {
        RegisteredClient.Builder builder = RegisteredClient.withId("probe")
                .clientId(CLIENT_ID)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(REDIRECT_URI);
        if (settings != null) {
            builder.clientSettings(settings);
        }
        return builder.build();
    }
}