package top.bcw2.slotsync.oauth;

import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.web.csrf.CsrfToken;

/// 从请求里取 CSRF 令牌（确认页表单回填用）。
///
/// Spring Security 的 `CsrfFilter` 会把令牌写进请求属性 `CsrfToken.class.getName()`：
/// 默认的 XOR handler 放的是**该请求的掩码值**（每次请求重新掩码，底层令牌不变），
/// 提交回来后由 filter 解掩码再比对，所以直接回填这个值就能通过校验。
///
/// 属性值的具体类型随 Spring Security 版本可能是 `CsrfToken` 本身，也可能是延迟加载的
/// `Supplier`，这里两种都兼容。
public final class CsrfTokens {

    /// 表单回填用的参数名（与 `CsrfToken#getParameterName()` 一致）。
    public static final String PARAMETER_NAME = "_csrf";

    private CsrfTokens() {
    }

    /// 取当前请求的 CSRF 令牌；取不到返回 null（调用方按「缺令牌」处理，fail closed）。
    public static String resolve(HttpServletRequest request) {
        CsrfToken token = asToken(request.getAttribute(CsrfToken.class.getName()));
        return token == null ? null : token.getToken();
    }

    private static CsrfToken asToken(Object attribute) {
        if (attribute instanceof CsrfToken token) {
            return token;
        }
        if (attribute instanceof Supplier<?> supplier) {
            Object resolved = supplier.get();
            return resolved instanceof CsrfToken token ? token : null;
        }
        return null;
    }
}
