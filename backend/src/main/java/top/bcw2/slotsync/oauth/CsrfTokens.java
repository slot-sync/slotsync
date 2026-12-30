package top.bcw2.slotsync.oauth;

import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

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

    /// 请求头名（与 `CsrfToken#getHeaderName()` 一致）：WebUI 的 XHR 用它带令牌。
    public static final String HEADER_NAME = "X-CSRF-TOKEN";

    private CsrfTokens() {
    }

    /// 生产同款的 CSRF 令牌解析器（显式钉住，别让默认值漂移）。
    ///
    /// 取值来源固定为：**请求头 `X-CSRF-TOKEN` 优先，其次表单参数 `_csrf`**；
    /// 提交的是掩码值时由 handler 解掩码（XOR）再比对。
    ///
    /// 显式配置的意义：框架默认值若变化（例如换成只认请求头的 handler），
    /// 服务端直出页面提交的 `_csrf` 参数会被静默拒绝（403）。这里把它钉在代码里，
    /// 测试也用同一个实例（见 `ConsentCsrfTest`）。
    public static CsrfTokenRequestHandler requestHandler() {
        return new XorCsrfTokenRequestAttributeHandler();
    }

    /// 生产同款的 CSRF Cookie 仓库。
    ///
    /// 仓库默认的请求头名是 `X-XSRF-TOKEN`，而 WebUI 与确认页统一使用
    /// {@link #HEADER_NAME}；不显式对齐的话，Cookie 仓库会让 `CsrfFilter`
    /// 只认 `X-XSRF-TOKEN`，WebUI 的 `X-CSRF-TOKEN` 请求头在到达业务前就被 403。
    public static CookieCsrfTokenRepository cookieTokenRepository() {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setHeaderName(HEADER_NAME);
        return repository;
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
