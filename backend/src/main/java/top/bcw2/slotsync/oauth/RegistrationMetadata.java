package top.bcw2.slotsync.oauth;

import java.util.function.Consumer;

import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationServerMetadata;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.oidc.OidcProviderConfiguration;
import org.springframework.web.util.UriComponentsBuilder;

/// 在两个元数据文档里披露 `registration_endpoint`（RFC 8414 §2 / OIDC Discovery）。
///
/// 绝对地址在**过滤器运行期**用当前 `AuthorizationServerContext` 的 issuer 拼出来：
/// issuer 没显式配置时框架按当前请求推导，所以不能在构造 bean 时提前算死。
/// 端点关闭、没有上下文或 issuer 为空时什么都不披露（宁可少一个字段，也不披露一个
/// 打不开的地址）。
final class RegistrationMetadata {

    private RegistrationMetadata() {
    }

    /// `/.well-known/oauth-authorization-server`。
    static Consumer<OAuth2AuthorizationServerMetadata.Builder> authorizationServer(boolean enabled) {
        return metadata -> {
            String endpoint = endpoint(enabled);
            if (endpoint != null) {
                metadata.clientRegistrationEndpoint(endpoint);
            }
        };
    }

    /// `/.well-known/openid-configuration`。
    ///
    /// `OidcProviderConfiguration.Builder` 继承自授权服务器元数据的 builder，但没有
    /// 单独暴露 `clientRegistrationEndpoint(...)`，按 claim 写入（序列化键同名）。
    static Consumer<OidcProviderConfiguration.Builder> openid(boolean enabled) {
        return metadata -> {
            String endpoint = endpoint(enabled);
            if (endpoint != null) {
                metadata.claim("registration_endpoint", endpoint);
            }
        };
    }

    static String endpoint(boolean enabled) {
        if (!enabled) {
            return null;
        }
        AuthorizationServerContext context = AuthorizationServerContextHolder.getContext();
        if (context == null) {
            return null;
        }
        String issuer = context.getIssuer();
        if (issuer == null || issuer.isBlank()) {
            return null;
        }
        return UriComponentsBuilder.fromUriString(issuer)
                .path(ClientRegistrationController.ENDPOINT)
                .build()
                .toUriString();
    }
}
