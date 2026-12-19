package top.bcw2.slotsync.oauth;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/// 从当前 HTTP 请求里取出设备标识（`label`）。
///
/// 设备标识由客户端自己算、自己按 User-Agent 规范组装（见 SDK 侧约定：
/// `Mozilla/5.0 (<platform>) CLI/<version>`），服务端**不解析**它：
/// 原样取 `User-Agent` 头，只做空白规整和长度截断。这样客户端换一种设备串写法
/// 也不需要改服务端。
///
/// 这里只在 token 端点保存授权时被调用（见 [LabelRecordingOAuth2AuthorizationService]），
/// 请求来自 `RequestContextHolder`，因此非 Web 线程（测试、后台任务）取不到值时返回 null。
final class DeviceLabel {

    /// 与 `token_label.label` 列宽一致。
    static final int MAX_LENGTH = 255;

    private DeviceLabel() {
    }

    /// 当前请求的 User-Agent；不在请求线程里、或客户端没带 → null。
    static String currentRequest() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        HttpServletRequest request = attributes.getRequest();
        return fromUserAgent(request.getHeader(HttpHeaders.USER_AGENT));
    }

    /// 规整 User-Agent：折叠空白、去首尾、超长截断；空串视为没有。
    static String fromUserAgent(String userAgent) {
        if (userAgent == null) {
            return null;
        }
        String normalized = userAgent.trim().replaceAll("\\s+", " ");
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() <= MAX_LENGTH) {
            return normalized;
        }
        int end = MAX_LENGTH;
        // 不把代理对劈成两半（否则存进 UTF-8 列会变成替换字符）。
        if (Character.isHighSurrogate(normalized.charAt(end - 1))) {
            end--;
        }
        return normalized.substring(0, end);
    }
}
