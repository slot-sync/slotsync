package top.bcw2.slotsync.oauth;

import java.util.Set;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
// import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationContext;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationValidator;

/// 替换 SAS 默认的 scope 校验（默认要求 requested scope ⊆ registeredClient.scopes，
/// 而本项目的权限点按 cid 动态申请，无法预注册）。
///
/// 保留 `redirect_uri` 的官方校验（回跳地址必须已登记、精确匹配、loopback 允许任意端口），
/// 这决定 client/redirect_uri 校验失败时是否 400 不回跳——与 SAS 默认行为一致。
/// 其余校验（grant_type、PKCE、prompt）仍由框架在 provider 内单独执行，本类不重复。
///
/// 动态注册的 client 可以声明 scope 模板（{@link ScopeTemplate}）：此时除形态外，
/// 每个请求的 scope 还必须被某个模板覆盖。yaml 静态 client 没有模板，行为不变。
public final class CidScopeValidator implements java.util.function.Consumer<OAuth2AuthorizationCodeRequestAuthenticationContext> {

    private static final String ERROR_URI = "https://datatracker.ietf.org/doc/html/rfc6749#section-4.1.2.1";

    public static final CidScopeValidator INSTANCE = new CidScopeValidator();

    @Override
    public void accept(OAuth2AuthorizationCodeRequestAuthenticationContext context) {
        OAuth2AuthorizationCodeRequestAuthenticationValidator.DEFAULT_REDIRECT_URI_VALIDATOR.accept(context);

        OAuth2AuthorizationCodeRequestAuthenticationToken authentication = context.getAuthentication();
        Set<String> scopes = authentication.getScopes();
        if (scopes == null || scopes.isEmpty()) {
            throw invalidScope("OAuth 2.0 Parameter: scope", authentication);
        }
        for (String scope : scopes) {
            // openid 是 OIDC 的标准 scope，与按 cid 动态申请的权限点并存。
            if (!CidScopes.isValid(scope) && !OidcScopes.OPENID.equals(scope)) {
                throw invalidScope("Unsupported scope: " + scope, authentication);
            }
        }
        ScopeTemplate template = ScopeTemplate.of(context.getRegisteredClient());
        if (template != null) {
            for (String scope : scopes) {
                if (!OidcScopes.OPENID.equals(scope) && !template.allows(scope)) {
                    throw invalidScope("Scope is not allowed by the client's scope template: " + scope, authentication);
                }
            }
        }
    }

    private static OAuth2AuthorizationCodeRequestAuthenticationException invalidScope(String description,
            OAuth2AuthorizationCodeRequestAuthenticationToken authentication) {
        return new OAuth2AuthorizationCodeRequestAuthenticationException(
                new OAuth2Error(OAuth2ErrorCodes.INVALID_SCOPE, description, ERROR_URI), authentication);
    }
}