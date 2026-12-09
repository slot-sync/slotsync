package top.bcw2.slotsync.oauth;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/// 写路径配额校验：单 slot 上限超限 `413`，用户总字节配额超限 `507`。
///
/// 以 `Content-Length` 与实际写入字节数中可信的那个判定；chunked（长度未知）请求放行，
/// 由数据面在写入过程中按需截断/拒绝（p1 上限 64KiB，客户端 SDK 始终发送定长 JSON）。
/// 已用量取自 {@link UserByteUsage}（{@code SlotBytesUsage} 实时 `SUM(slot.size)` 派生）。
public class QuotaFilter extends OncePerRequestFilter {

    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH");

    private final QuotaProperties properties;

    private final UserByteUsage userByteUsage;

    private final ObjectMapper objectMapper;

    public QuotaFilter(QuotaProperties properties, UserByteUsage userByteUsage, ObjectMapper objectMapper) {
        this.properties = properties;
        this.userByteUsage = userByteUsage;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!WRITE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            filterChain.doFilter(request, response);
            return;
        }
        long contentLength = request.getContentLengthLong();
        if (contentLength < 0) {
            filterChain.doFilter(request, response);
            return;
        }
        if (contentLength > this.properties.getMaxObjectBytes()) {
            OAuthErrorWriter.write(response, objectMapper, 413, "payload_too_large",
                    "单个 slot 上限为 " + this.properties.getMaxObjectBytes() + " 字节");
            return;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            long used = this.userByteUsage.usedBytes(authentication.getName());
            if (used + contentLength > this.properties.getMaxUserBytes()) {
                OAuthErrorWriter.write(response, objectMapper, 507, "quota_exceeded",
                        "用户总字节配额不足（上限 " + this.properties.getMaxUserBytes() + " 字节）");
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RateLimitFilter.path(request).startsWith("/dp/v1/clients/");
    }
}