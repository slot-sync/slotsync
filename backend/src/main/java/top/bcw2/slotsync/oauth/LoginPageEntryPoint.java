package top.bcw2.slotsync.oauth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;

import top.bcw2.slotsync.common.ContinueTarget;

/// 跳登录页时把原请求地址带在 `continue` 参数里。
///
/// OAuth 授权端点未登录 → 这里重定向到 WebUI 登录页，并把
/// `/oauth2/authorize?...` 原样带过去；登录成功后登录页按它回到授权端点，
/// 授权流不丢上下文（`state`、`policy` 等扩展参数都在原 query 里）。
public class LoginPageEntryPoint extends LoginUrlAuthenticationEntryPoint {

    public LoginPageEntryPoint(String loginPage) {
        super(loginPage);
    }

    @Override
    protected String buildRedirectUrlToLoginPage(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) {
        String base = super.buildRedirectUrlToLoginPage(request, response, authException);
        String target = request.getRequestURI();
        String query = request.getQueryString();
        if (query != null && !query.isBlank()) {
            target = target + "?" + query;
        }
        String separator = base.contains("?") ? "&" : "?";
        return base + separator + ContinueTarget.PARAMETER + "="
                + URLEncoder.encode(target, StandardCharsets.UTF_8);
    }
}
