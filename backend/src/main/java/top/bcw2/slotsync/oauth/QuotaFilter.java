package top.bcw2.slotsync.oauth;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/// 写路径配额校验：单 slot 上限超限 `413`，用户总字节或 cid 字节配额超限 `507`。
///
/// 体积按**真实读到的字节数**判定，不信任 `Content-Length`：请求体先按上限读入
/// （最多多读 1 字节用于判定超限），读到的字节再回放给下游。因此 chunked（长度未知）
/// 与伪造 `Content-Length` 的请求都按真实体积计入配额，无法绕过。
/// 已用量取自 {@link UserByteUsage}（{@code SlotBytesUsage} 实时 `SUM(slot.size)` 派生）。
public class QuotaFilter extends OncePerRequestFilter {

    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH");

    private final QuotaProperties properties;

    private final UserByteUsage userByteUsage;

    private final ObjectMapper objectMapper;

    private final QuotaLimits limits;

    private final top.bcw2.slotsync.dp.SharingAccessService sharingAccess;

    public QuotaFilter(QuotaProperties properties, UserByteUsage userByteUsage, ObjectMapper objectMapper) {
        this(properties, userByteUsage, objectMapper, QuotaLimits.fixed(properties));
    }

    public QuotaFilter(QuotaProperties properties, UserByteUsage userByteUsage, ObjectMapper objectMapper,
            QuotaLimits limits) {
        this(properties, userByteUsage, objectMapper, limits, null);
    }

    public QuotaFilter(QuotaProperties properties, UserByteUsage userByteUsage, ObjectMapper objectMapper,
            QuotaLimits limits, top.bcw2.slotsync.dp.SharingAccessService sharingAccess) {
        this.properties = properties;
        this.userByteUsage = userByteUsage;
        this.objectMapper = objectMapper;
        this.limits = limits;
        this.sharingAccess = sharingAccess;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!WRITE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            filterChain.doFilter(request, response);
            return;
        }
        long limit = this.limits.maxObjectBytes();
        byte[] body = readAtMost(request, limit);
        if (body.length > limit) {
            OAuthErrorWriter.write(response, objectMapper, 413, "payload_too_large",
                    "单个 slot 上限为 " + limit + " 字节");
            return;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)) {
            String cid = cidOf(RateLimitFilter.path(request));
            String owner = cid == null || this.sharingAccess == null
                    ? authentication.getName() : this.sharingAccess.quotaOwner(cid);
            long used = this.userByteUsage.usedBytes(owner);
            long maxUserBytes = this.limits.maxUserBytes(owner);
            // 写成减法比较，避免 used + body 溢出（used 可能是很大的累计值）。
            if (body.length > maxUserBytes || used > maxUserBytes - body.length) {
                OAuthErrorWriter.write(response, objectMapper, 507, "quota_exceeded",
                        "用户总字节配额不足（上限 " + maxUserBytes + " 字节）");
                return;
            }
            if (cid != null) {
                long usedCid = this.userByteUsage.usedCidBytes(owner, cid);
                long maxCidBytes = this.limits.maxCidBytes(owner, cid);
                if (body.length > maxCidBytes || usedCid > maxCidBytes - body.length) {
                    OAuthErrorWriter.write(response, objectMapper, 507, "quota_exceeded",
                            "cid 字节配额不足（上限 " + maxCidBytes + " 字节）");
                    return;
                }
            }
        }
        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    /// 从 `/dp/v1/clients/{cid}/...` 提取 cid（URL 解码后与路径变量一致）。
    static String cidOf(String path) {
        String prefix = "/dp/v1/clients/";
        if (path == null || !path.startsWith(prefix)) {
            return null;
        }
        String rest = path.substring(prefix.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return null;
        }
        return URLDecoder.decode(rest.substring(0, slash), StandardCharsets.UTF_8);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !RateLimitFilter.path(request).startsWith("/dp/v1/clients/");
    }

    /// 最多读 `limit + 1` 字节：多读的 1 字节用来判定「超限」，避免把超大请求体整个读进内存。
    private static byte[] readAtMost(HttpServletRequest request, long limit) throws IOException {
        long capped = limit >= Integer.MAX_VALUE - 1L ? Integer.MAX_VALUE : Math.max(limit, 0L) + 1L;
        return request.getInputStream().readNBytes((int) capped);
    }

    /// 把已读入内存的请求体回放给下游（控制器 `@RequestBody byte[]` 仍能读到内容）。
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream source = new ByteArrayInputStream(this.body);
            return new ServletInputStream() {

                @Override
                public boolean isFinished() {
                    return source.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("异步读取不受支持");
                }

                @Override
                public int read() {
                    return source.read();
                }

                @Override
                public int read(byte[] bytes, int offset, int length) {
                    return source.read(bytes, offset, length);
                }

                @Override
                public int available() {
                    return source.available();
                }
            };
        }

        @Override
        public int getContentLength() {
            return this.body.length;
        }

        @Override
        public long getContentLengthLong() {
            return this.body.length;
        }
    }
}
