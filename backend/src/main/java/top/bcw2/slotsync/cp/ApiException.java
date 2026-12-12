package top.bcw2.slotsync.cp;

import org.springframework.http.HttpStatus;

/// 控制面业务异常：由 {@link ApiExceptionHandler} 转统一错误体。
///
/// 便于 service 层直接以状态码 + 机器可读码失败，controller 不重复拼 ResponseEntity。
public class ApiException extends RuntimeException {

    private final HttpStatus status;

    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", message);
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "forbidden", message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "not_found", message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "conflict", message);
    }

    /// 423 `login_locked`：账号被锁，或该来源 IP 的失败次数超限。
    ///
    /// 与 401 `unauthorized` 分开，是「可区分」这项验收的基础：客户端据此显示
    /// 「稍后再试 / 联系管理员」而不是「密码错误」。
    public static ApiException locked(String message) {
        return new ApiException(HttpStatus.LOCKED, "login_locked", message);
    }

    /// 403 `email_verification_required`：账号还处在待验证状态，尚未激活。
    ///
    /// 只用于资源请求（含刷新令牌）；登录、注册、账号删除、重发验证信不经过它，
    /// 所以待验证账号仍能拿到凭证（见 `EmailVerificationGate`）。
    public static ApiException verificationRequired(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "email_verification_required", message);
    }

    /// 503 `mail_unavailable`：发信后端不可用。部署问题，不是用户输入问题。
    public static ApiException mailUnavailable(String message) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "mail_unavailable", message);
    }

    /// 429 `too_many_requests`：同一账号在窗口内重发次数超过上限。
    public static ApiException tooManyRequests(String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "too_many_requests", message);
    }

    /// 401 `totp_required`：密码已通过，但账号启用了两步验证，需要随密码一起提交 6 位动态码。
    ///
    /// 与 `unauthorized` 分开：客户端据此展开动态码输入框，而不是提示密码错误。
    public static ApiException totpRequired(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "totp_required", message);
    }
}