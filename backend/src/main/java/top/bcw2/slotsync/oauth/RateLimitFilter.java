package top.bcw2.slotsync.oauth;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/// user 维度限流（Bucket4j 内存桶，每套预算一个 filter 实例；库托管不手搓）。
///
/// 由 `SecurityConfig` 挂在各安全链的 `AuthorizationFilter` 之后：到达这里时认证与授权已通过，
/// 用户身份在 `SecurityContextHolder` 中；匿名请求在链前面就被 401/302，不消耗预算。
/// 预算为用户级、不下发客户端，默认数据面 120 次/分钟、控制面 240 次/分钟（yaml 可调）。
///
/// 数据面与控制面各用独立实例（各自的桶表、各自的预算）：两者互不消耗（issue #48）。
/// 多实例部署时内存桶是「每实例预算」。
public class RateLimitFilter extends OncePerRequestFilter {

    private final long capacity;

    private final Duration refillPeriod;

    private final String pathPrefix;

    private final ObjectMapper objectMapper;

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    /// 数据面预算（`slotsync.rate-limit.*`，只作用于 `/dp/**`）。
    public RateLimitFilter(RateLimitProperties properties, ObjectMapper objectMapper) {
        this(properties.getCapacity(), properties.getRefillPeriod(), objectMapper, "/dp/");
    }

    /// 一般形态：指定一套独立预算（容量 / 补充窗口）与它作用的路径前缀。
    public RateLimitFilter(long capacity, Duration refillPeriod, ObjectMapper objectMapper, String pathPrefix) {
        this.capacity = Math.max(1L, capacity);
        this.refillPeriod = refillPeriod;
        this.pathPrefix = pathPrefix;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            filterChain.doFilter(request, response);
            return;
        }
        Bucket bucket = this.buckets.computeIfAbsent(authentication.getName(), name -> newBucket());
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        if (!probe.isConsumed()) {
            long retryAfterSeconds = Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()) + 1L);
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
            OAuthErrorWriter.write(response, this.objectMapper, 429, "rate_limited", "请求过于频繁，请稍后重试");
            return;
        }
        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !path(request).startsWith(this.pathPrefix);
    }

    private Bucket newBucket() {
        return Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(this.capacity).refillGreedy(this.capacity, this.refillPeriod).build())
                .build();
    }

    static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}
