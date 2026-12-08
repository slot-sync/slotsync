package top.bcw2.slotsync.oauth;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
// import org.springframework.security.oauth2.server.authorization.authentication.OAuth2TokenRevocationAuthenticationToken;
import org.springframework.security.web.authentication.AuthenticationConverter;

/// RFC 7009 的 `token_type_hint` 限制：p1 只支持 `access_token` / `refresh_token`
/// （缺省视为不提示）。`id_token`、`device_code` 等 hint 不属于本项目的签发面，
/// 按 RFC 7009 §2.1 回 `unsupported_token_type`，而不是静默 200 假装处理过。
///
/// 本 converter 只做 hint 校验，实际 token 解析仍交给框架默认 converter 与
/// `OAuth2TokenRevocationAuthenticationProvider`；故在框架 converter 之前执行，
/// 非法 hint 时直接抛错（filter 会转 400 JSON），合法 hint 时返回 null 继续后续链。
public final class RevocationHintConverter implements AuthenticationConverter {

    @Override
    public Authentication convert(HttpServletRequest request) {
        if (request.getParameter(OAuth2ParameterNames.TOKEN) == null) {
            return null;
        }
        String[] hints = request.getParameterValues(OAuth2ParameterNames.TOKEN_TYPE_HINT);
        if (hints == null || hints.length == 0) {
            return null;
        }
        if (hints.length > 1) {
            throw new OAuth2AuthenticationException(new OAuth2Error("invalid_request",
                    "Multiple " + OAuth2ParameterNames.TOKEN_TYPE_HINT + " parameter values", null));
        }
        String hint = hints[0];
        if (!"access_token".equals(hint) && !"refresh_token".equals(hint)) {
            throw new OAuth2AuthenticationException(new OAuth2Error("unsupported_token_type",
                    "Unsupported " + OAuth2ParameterNames.TOKEN_TYPE_HINT + ": " + hint, null));
        }
        return null;
    }
}