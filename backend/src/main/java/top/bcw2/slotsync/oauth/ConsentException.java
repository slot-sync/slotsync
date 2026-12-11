package top.bcw2.slotsync.oauth;

/// 授权确认流程的业务异常（参数缺失、授权请求失效、客户端未登记、策略不合法等）。
///
/// 服务端确认页（HTML）与 WebUI 授权页（JSON）共用同一套判定逻辑，各自把它
/// 映射成自己的错误形态（HTML 400 页 / JSON `{"error":...,"message":...}`）。
public class ConsentException extends RuntimeException {

    private final String code;

    public ConsentException(String message) {
        this("invalid_request", message);
    }

    public ConsentException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return this.code;
    }
}
