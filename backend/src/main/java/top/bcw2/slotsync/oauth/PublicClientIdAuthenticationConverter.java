package top.bcw2.slotsync.oauth;

import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.web.authentication.AuthenticationConverter;
import org.springframework.util.StringUtils;

/// public client 的凭据载体：p1 的 client 全为 `NONE` 认证方式，刷新/吊销/自省请求只带 `client_id`。
///
/// SAS 默认的 public-client converter 只在 PKCE code 换 token 时生效，框架的
/// `CodeVerifierAuthenticator` 对非 authorization_code 请求直接拒绝（refresh/revoke 全部
/// invalid_grant），因此需要本 converter 把「单个 client_id + refresh_token / token 参数」
/// 的请求包装成 `OAuth2ClientAuthenticationToken`，由 {@link PublicClientIdAuthenticationProvider}
/// 按 client_id 认证。换 token 请求（code + code_verifier）不在此转换，保持框架 PKCE 路径。
public final class PublicClientIdAuthenticationConverter implements AuthenticationConverter {

    @Override
    public Authentication convert(HttpServletRequest request) {
        String clientId = request.getParameter(OAuth2ParameterNames.CLIENT_ID);
        if (!StringUtils.hasText(clientId)) {
            return null;
        }
        if (isPkceTokenRequest(request)) {
            return null;
        }
        boolean carrierPresent = AuthorizationGrantType.REFRESH_TOKEN.getValue()
                .equals(request.getParameter(OAuth2ParameterNames.GRANT_TYPE))
                || request.getParameter(OAuth2ParameterNames.TOKEN) != null;
        if (!carrierPresent) {
            return null;
        }
        Map<String, Object> additionalParameters = new HashMap<>();
        request.getParameterMap().forEach((name, values) -> {
            if (OAuth2ParameterNames.CLIENT_ID.equals(name)) {
                return;
            }
            additionalParameters.put(name, values.length == 1 ? values[0] : values);
        });
        return new OAuth2ClientAuthenticationToken(clientId, ClientAuthenticationMethod.NONE, null, additionalParameters);
    }

    /// 与 SAS `OAuth2EndpointUtils.matchesPkceTokenRequest` 同口径：走框架默认的 code+verifier 路径。
    private static boolean isPkceTokenRequest(HttpServletRequest request) {
        return "/oauth2/token".equals(request.getServletPath())
                && AuthorizationGrantType.AUTHORIZATION_CODE.getValue()
                        .equals(request.getParameter(OAuth2ParameterNames.GRANT_TYPE))
                && request.getParameter(OAuth2ParameterNames.CODE) != null
                && request.getParameter("code_verifier") != null;
    }
}