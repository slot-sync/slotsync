package top.bcw2.slotsync.oauth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/// 会话失效时的 JSON 入口点：给 WebUI 的 XHR 用（不是浏览器导航）。
///
/// 浏览器导航未登录要跳登录页；XHR 再跟着跳会把 HTML 当 JSON 返回，
/// 这里直接给 401 + 统一错误体，WebUI 据此回到登录视图。
public class JsonUnauthorizedEntryPoint implements AuthenticationEntryPoint {

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) throws IOException {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"会话已失效，请重新登录\"}");
    }
}
