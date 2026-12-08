package top.bcw2.slotsync.oauth;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationToken;
import org.springframework.security.web.authentication.AuthenticationConverter;

/// RFC 7009 的吊销请求解析：p1 client 均为 public client（无 secret），
/// 规范表单只有 `token` 与可选 `token_type_hint`，不带客户端凭证。
///
/// 框架默认 converter 要求 `SecurityContext` 里已有客户端认证（否则 302 去登录页），
/// 故此处按 token 解析、客户端身份缺失时以匿名主体占位；token 归属校验由
/// {@link PublicClientRevocationAuthenticationProvider} 之外的服务端逻辑保证——
/// p1 吊销只要求持有 token 本身（等价于 bearer 证明），与 RFC 7009 对 public client 的取舍一致。
public final class PublicClientRevocationAuthenticationConverter implements AuthenticationConverter {

    static final Authentication ANONYMOUS_PRINCIPAL = new AnonymousAuthenticationToken("slotsync-revocation",
            "anonymous", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

    @Override
    public Authentication convert(HttpServletRequest request) {
        String token = singleValue(request, OAuth2ParameterNames.TOKEN, true);
        String hint = singleValue(request, OAuth2ParameterNames.TOKEN_TYPE_HINT, false);
        return new OAuth2TokenRevocationAuthenticationToken(token, clientPrincipal(), hint);
    }

    private static String singleValue(HttpServletRequest request, String name, boolean required) {
        String[] values = request.getParameterValues(name);
        if (values == null || values.length == 0 || values[0] == null || values[0].isEmpty()) {
            if (required) {
                throw error(name);
            }
            return null;
        }
        if (values.length > 1) {
            throw error(name);
        }
        return values[0];
    }

    private static Authentication clientPrincipal() {
        Authentication current = SecurityContextHolder.getContext().getAuthentication();
        if (current == null || current instanceof AnonymousAuthenticationToken) {
            return ANONYMOUS_PRINCIPAL;
        }
        return current;
    }

    private static OAuth2AuthenticationException error(String parameterName) {
        return new OAuth2AuthenticationException(new OAuth2Error("invalid_request",
                "OAuth 2.0 Token Revocation Parameter: " + parameterName, null));
    }
}