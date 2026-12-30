package top.bcw2.slotsync.oauth;

import java.util.List;
import java.util.function.Consumer;

import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.oidc.OidcProviderConfiguration;

/// `/.well-known/openid-configuration` 的元数据定制。
///
/// Spring Authorization Server 的默认披露面向「机密客户端 + 全部 grant 类型」，与本项目不符：
/// 这里按真实能力收敛为 public client（token/revoke 端点认证方式 `none`）、仅
/// authorization_code/refresh_token/device_code、opaque access token（不绑定 TLS 客户端证书）。
///
/// `scopes_supported` 只声明 `openid`：cid 权限点按请求动态申请，无法在元数据中枚举。
public final class OidcProviderMetadata implements Consumer<OidcProviderConfiguration.Builder> {

    public static final OidcProviderMetadata INSTANCE = new OidcProviderMetadata();

    private OidcProviderMetadata() {
    }

    @Override
    public void accept(OidcProviderConfiguration.Builder metadata) {
        metadata.grantTypes(grants -> {
                    grants.clear();
                    grants.add(AuthorizationGrantType.AUTHORIZATION_CODE.getValue());
                    grants.add(AuthorizationGrantType.REFRESH_TOKEN.getValue());
                    grants.add(DeviceGrant.GRANT_TYPE_VALUE);
                })
                .tokenEndpointAuthenticationMethods(methods -> {
                    methods.clear();
                    methods.add(ClientAuthenticationMethod.NONE.getValue());
                })
                .tokenRevocationEndpointAuthenticationMethods(methods -> {
                    methods.clear();
                    methods.add(ClientAuthenticationMethod.NONE.getValue());
                })
                .tlsClientCertificateBoundAccessTokens(false)
                .claim("claims_supported", List.of("iss", "sub", "aud", "exp", "iat",
                        "nonce", "sid", "auth_time", "azp"));
    }
}