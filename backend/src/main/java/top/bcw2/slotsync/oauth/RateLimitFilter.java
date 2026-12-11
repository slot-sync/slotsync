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

/// user 维度限流（Bucket4j 内存桶，单 filter；库托管不手搓）。
///
/// 由 `SecurityConfig` 挂在各安全链的 `AuthorizationFilter` 之后：到达这里时认证与授权已通过，
/// 用户身份在 `SecurityContextHolder` 中；匿名请求在链前面就被 401/302，不消耗预算。
/// 预算为用户级、不下发客户端，默认 600 次/分钟（yaml 可调），给列表对账轮询留额度。
///
/// 多实例部署时内存桶是「每实例预算」；p1 单实例部署，故可接受。超限 `429` + `Retry-After`。
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimitProperties properties;

    private final ObjectMapper objectMapper;

    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(RateLimitProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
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
            OAuthErrorWriter.write(response, objectMapper, 429, "rate_limited", "请求过于频繁，请稍后重试");
            return;
        }
        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        return !(path.startsWith("/dp/") || path.startsWith("/cp/"));
    }

    private Bucket newBucket() {
        long capacity = Math.max(1L, this.properties.getCapacity());
        Duration period = this.properties.getRefillPeriod();
        return Bucket.builder()
                .addLimit(Bandwidth.builder().capacity(capacity).refillGreedy(capacity, period).build())
                .build();
    }

    static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}