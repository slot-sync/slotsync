package top.bcw2.slotsync.oauth;

import org.springframework.http.HttpStatus;

/// 注册端点的失败：携带 RFC 7591 §3.2.2 的 `error` 码与 HTTP 状态。
///
/// 单独一个异常类型而不是复用 `ApiException`：`ApiException` 是控制面 REST 的
/// `{error,message}` 口径，注册端点按协议用 `{error,error_description}`。
public class ClientRegistrationException extends RuntimeException {

    static final String INVALID_REDIRECT_URI = "invalid_redirect_uri";

    static final String INVALID_CLIENT_METADATA = "invalid_client_metadata";

    static final String TOO_MANY_REQUESTS = "too_many_requests";

    private final HttpStatus status;

    private final String error;

    private final String description;

    public ClientRegistrationException(HttpStatus status, String error, String description) {
        super(description);
        this.status = status;
        this.error = error;
        this.description = description;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    public String getDescription() {
        return description;
    }
}
