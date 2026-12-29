package top.bcw2.slotsync.oauth;

import java.util.List;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.oidc.web.OidcProviderConfigurationEndpointFilter;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;

import static org.assertj.core.api.Assertions.assertThat;

/// `/.well-known/openid-configuration` 的披露内容测试。
///
/// 直接驱动 SAS 的 `OidcProviderConfigurationEndpointFilter`，避免为元数据测试拉起数据库；
/// 断言的是本项目 [#OidcProviderMetadata] 定制后对外承诺的能力，以及动态注册端点
/// （`RegistrationMetadata`）是否按开关出现。
class OidcProviderConfigurationFilterTest {

    private static final String ISSUER = "https://issuer.example";

    @AfterEach
    void clearContext() {
        AuthorizationServerContextHolder.resetContext();
    }

    @Test
    void discoveryDescribesPublicClientAuthorizationCodeFlow() throws Exception {
        String body = discovery(true);

        assertThat(JsonPath.<String>read(body, "$.issuer")).isEqualTo(ISSUER);
        assertThat(JsonPath.<String>read(body, "$.authorization_endpoint")).isEqualTo(ISSUER + "/oauth2/authorize");
        assertThat(JsonPath.<String>read(body, "$.token_endpoint")).isEqualTo(ISSUER + "/oauth2/token");
        assertThat(JsonPath.<String>read(body, "$.jwks_uri")).isEqualTo(ISSUER + "/oauth2/jwks");
        assertThat(JsonPath.<String>read(body, "$.userinfo_endpoint")).isEqualTo(ISSUER + "/userinfo");
        assertThat(JsonPath.<String>read(body, "$.end_session_endpoint")).isEqualTo(ISSUER + "/connect/logout");

        // 只承接公开客户端：授权码 + 刷新令牌 + 设备授权，token/revoke 端点不要求 client secret。
        assertThat(JsonPath.<List<String>>read(body, "$.grant_types_supported"))
                .containsExactly("authorization_code", "refresh_token", DeviceGrant.GRANT_TYPE_VALUE);
        assertThat(JsonPath.<String>read(body, "$.device_authorization_endpoint"))
                .isEqualTo(ISSUER + DeviceGrant.DEVICE_AUTHORIZATION_ENDPOINT);
        assertThat(JsonPath.<List<String>>read(body, "$.token_endpoint_auth_methods_supported"))
                .containsExactly("none");
        assertThat(JsonPath.<List<String>>read(body, "$.revocation_endpoint_auth_methods_supported"))
                .containsExactly("none");

        // access token 是 opaque，元数据不能声称 TLS 绑定。
        assertThat(JsonPath.<Boolean>read(body, "$.tls_client_certificate_bound_access_tokens")).isFalse();

        assertThat(JsonPath.<List<String>>read(body, "$.scopes_supported")).containsExactly("openid");
        assertThat(JsonPath.<List<String>>read(body, "$.code_challenge_methods_supported")).containsExactly("S256");
        assertThat(JsonPath.<List<String>>read(body, "$.claims_supported"))
                .contains("iss", "sub", "aud", "exp", "iat", "nonce", "sid", "auth_time", "azp");

        // RFC 7591 §3：注册端点必须能被客户端从元数据里发现（绝对地址）。
        assertThat(JsonPath.<String>read(body, "$.registration_endpoint"))
                .isEqualTo(ISSUER + "/oauth2/register");
    }

    @Test
    void omitsRegistrationEndpointWhenRegistrationDisabled() throws Exception {
        String body = discovery(false);

        assertThat(body).doesNotContain("registration_endpoint");
    }

    private static String discovery(boolean registrationEnabled) throws Exception {
        AuthorizationServerSettings settings = AuthorizationServerSettings.builder()
                .issuer(ISSUER)
                .build();
        AuthorizationServerContextHolder.setContext(new AuthorizationServerContext() {
            @Override
            public String getIssuer() {
                return ISSUER;
            }

            @Override
            public AuthorizationServerSettings getAuthorizationServerSettings() {
                return settings;
            }
        });

        OidcProviderConfigurationEndpointFilter filter = new OidcProviderConfigurationEndpointFilter();
        filter.setProviderConfigurationCustomizer(OidcProviderMetadata.INSTANCE
                .andThen(RegistrationMetadata.openid(registrationEnabled))
                .andThen(DeviceMetadata.openid()));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/.well-known/openid-configuration");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(200);
        return response.getContentAsString();
    }
}
