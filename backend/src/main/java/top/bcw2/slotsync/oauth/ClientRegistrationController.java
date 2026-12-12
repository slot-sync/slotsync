package top.bcw2.slotsync.oauth;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/// RFC 7591 动态客户端注册端点（issue #32）。
///
/// 为什么不用 SAS 内建的 `OAuth2ClientRegistrationEndpointConfigurer`：它在装配时会对
/// 整条授权服务器链执行 `httpSecurity.oauth2ResourceServer(o -> o.jwt(...))`
/// （"Accept access tokens for Client Registration"），本项目的 access token 是 opaque、
/// 上下文里也没有 `JwtDecoder` bean —— 挂上去要么启动失败，要么全链每个请求多一层解
/// JWT 的过滤器。注册端点自己实现，安全链不动。
///
/// 错误体按 RFC 7591 §3.2.2（`error` + `error_description`）而不是控制面 REST 的
/// `{error,message}`：这是协议端点，与框架自带的 OAuth 端点保持同一口径。
@RestController
public class ClientRegistrationController {

    /// 端点路径：安全链的放行与免 CSRF、元数据披露都引用这里，避免字面量分散。
    public static final String ENDPOINT = "/oauth2/register";

    private final ClientRegistrationService registrations;

    public ClientRegistrationController(ClientRegistrationService registrations) {
        this.registrations = registrations;
    }

    @PostMapping(path = ENDPOINT, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ClientRegistrationResponse> register(@RequestBody ClientRegistrationRequest request,
            HttpServletRequest httpRequest) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(this.registrations.register(request, httpRequest.getRemoteAddr()));
    }

    @ExceptionHandler(ClientRegistrationException.class)
    public ResponseEntity<RegistrationError> handle(ClientRegistrationException exception) {
        return ResponseEntity.status(exception.getStatus())
                .body(new RegistrationError(exception.getError(), exception.getDescription()));
    }

    /// 请求体不是合法 JSON / 类型不匹配：协议口径仍是 `invalid_client_metadata`。
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<RegistrationError> handleUnreadable(HttpMessageNotReadableException exception) {
        return ResponseEntity.badRequest()
                .body(new RegistrationError(ClientRegistrationException.INVALID_CLIENT_METADATA,
                        "request body is not a valid client metadata document"));
    }

    /// RFC 7591 §3.2.2 的错误体。
    public record RegistrationError(String error, String error_description) {
    }
}
