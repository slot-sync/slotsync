package top.bcw2.slotsync.oauth;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.oauth2.server.resource.introspection.OAuth2IntrospectionAuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;

/// access token 是 opaque（非 JWT），资源服务器通过本 introspector 反查 authorization。
///
/// 由 `HashedJdbcOAuth2AuthorizationService.findByToken` 支持「存哈希、按明文反查」；
/// 本类不直接触库，只把 authorization 的 `client_id/scope/exp` 映射成 principal 与
/// `SCOPE_*` authorities，供 {@link CidScopeAuthorizationManager} 与资源服务器使用。
///
/// 独立吊销：token 被 revoke 后 authorization 的 access token 带 `invalidated` 元数据，
/// `findByToken` 仍返回该记录，此处按 `isActive()` 拒绝 → 401。
///
/// introspect 成功即视为 token 被「使用」一次，这里顺带记一次最后使用时间
/// （见 [TokenUsageRecorder]）——数据面的每个请求都会走到这里。
public final class HashedTokenIntrospector implements OpaqueTokenIntrospector {

    private final OAuth2AuthorizationService authorizationService;
    private final TokenUsageRecorder usage;

    public HashedTokenIntrospector(OAuth2AuthorizationService authorizationService, TokenUsageRecorder usage) {
        this.authorizationService = authorizationService;
        this.usage = usage;
    }

    @Override
    public OAuth2AuthenticatedPrincipal introspect(String token) {
        OAuth2Authorization authorization = this.authorizationService.findByToken(token, OAuth2TokenType.ACCESS_TOKEN);
        if (authorization == null) {
            throw new BadOpaqueTokenException("Invalid access token");
        }
        OAuth2Authorization.Token<OAuth2AccessToken> accessToken = authorization.getAccessToken();
        if (accessToken == null || !accessToken.isActive() || accessToken.getToken().getScopes() == null) {
            throw new BadOpaqueTokenException("Access token is not active");
        }
        this.usage.record(authorization.getId(), Instant.now());
        Collection<GrantedAuthority> authorities = new LinkedHashSet<>();
        accessToken.getToken().getScopes().stream()
                .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope))
                .forEach(authorities::add);

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", authorization.getPrincipalName());
        claims.put("client_id", authorization.getRegisteredClientId());
        claims.put("scope", accessToken.getToken().getScopes());
        if (accessToken.getToken().getExpiresAt() != null) {
            claims.put("exp", accessToken.getToken().getExpiresAt());
        }
        return new OAuth2IntrospectionAuthenticatedPrincipal(claims, authorities);
    }
}