package top.bcw2.slotsync.oauth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import top.bcw2.slotsync.common.ApiError;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/// 写 `{"error","message"}` 统一错误体（数据面/限流/配额/资源服务器拒绝共用）。
///
/// OAuth 协议端点自身的错误由 SAS 的 failure handler 按 RFC 6749/7009 形态输出，
/// 不经过本类。
public final class OAuthErrorWriter {

    private OAuthErrorWriter() {
    }

    public static void write(HttpServletResponse response, ObjectMapper objectMapper,
            int status, String error, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), new ApiError(error, message));
    }

    /// 401 带 `WWW-Authenticate: Bearer ...`（RFC 6750 §3.1），供资源服务器入口点使用。
    public static void writeBearer(HttpServletResponse response, ObjectMapper objectMapper,
            int status, String error, String message) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
                "Bearer realm=\"slotsync\", error=\"" + error + "\", error_description=\"" + message + "\"");
        write(response, objectMapper, status, error, message);
    }
}