package top.bcw2.slotsync.oauth;

import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationToken;
import org.springframework.util.Assert;

/// public client 的吊销：不要求客户端认证，按 token 值定位授权并吊销该 token；
/// 未知 token 按 RFC 7009 幂等返回 200（token 不存在 ≠ 调用失败）。
///
/// 该 provider 排在框架默认 provider 之前（configurer 把自定义 provider 插到列表头部），
/// 因此默认实现里「客户端必须已认证且必须与授权记录归属一致」的校验不会触发。
public final class PublicClientRevocationAuthenticationProvider implements AuthenticationProvider {

    private final OAuth2AuthorizationService authorizationService;

    public PublicClientRevocationAuthenticationProvider(OAuth2AuthorizationService authorizationService) {
        Assert.notNull(authorizationService, "authorizationService cannot be null");
        this.authorizationService = authorizationService;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        OAuth2TokenRevocationAuthenticationToken request = (OAuth2TokenRevocationAuthenticationToken) authentication;
        String rawToken = request.getToken();

        OAuth2Authorization authorization = this.authorizationService.findByToken(rawToken, null);
        if (authorization == null) {
            return request;
        }
        OAuth2Authorization.Token<OAuth2Token> token = authorization.getToken(rawToken);
        if (token == null) {
            return request;
        }
        OAuth2Authorization updated = OAuth2Authorization.from(authorization).invalidate(token.getToken()).build();
        this.authorizationService.save(updated);
        return new OAuth2TokenRevocationAuthenticationToken(token.getToken(), (Authentication) request.getPrincipal());
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return OAuth2TokenRevocationAuthenticationToken.class.isAssignableFrom(authentication);
    }
}