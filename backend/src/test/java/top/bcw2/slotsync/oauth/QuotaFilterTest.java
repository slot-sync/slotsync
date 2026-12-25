package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

// import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class QuotaFilterTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String name) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(name, null, List.of()));
    }

    private static QuotaProperties properties() {
        QuotaProperties properties = new QuotaProperties();
        properties.setMaxObjectBytes(16);
        properties.setMaxUserBytes(100);
        return properties;
    }

    private static QuotaFilter filter(QuotaProperties properties, UserByteUsage usage) {
        return new QuotaFilter(properties, usage, new ObjectMapper());
    }

    @Test
    void rejectsOversizedObjectWith413() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> 0L);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/alice/slots/a");
        request.setContent("0123456789abcdefXYZ".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("payload_too_large");
    }

    @Test
    void rejectsUserOverQuotaWith507() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> 95L);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/alice/slots/a");
        request.setContent("0123456789".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(507);
        assertThat(response.getContentAsString()).contains("quota_exceeded");
    }

    /// 长度未知（chunked）的请求体照样计入配额：旧实现直接放行，等于白送配额。
    @Test
    void countsChunkedBodyAgainstObjectLimit() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> 0L);
        MockHttpServletRequest request = new ChunkedRequest("PUT", "/dp/v1/clients/alice/slots/a",
                "0123456789abcdefXYZ".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("payload_too_large");
    }

    /// 伪造 `Content-Length`（声明很小、实际很大）不能绕过上限。
    @Test
    void ignoresForgedContentLength() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> 0L);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/alice/slots/a");
        request.setContent("0123456789abcdefXYZ".getBytes(StandardCharsets.UTF_8));
        request.addHeader("Content-Length", "1");

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("payload_too_large");
    }

    /// 请求体要能继续被下游读到（过滤器读过了，控制器还得能用）。
    @Test
    void passesBodyDownstream() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> 0L);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/alice/slots/a");
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));

        AtomicBoolean reached = new AtomicBoolean();
        AtomicReference<String> body = new AtomicReference<>();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
            reached.set(true);
            body.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        });

        assertThat(reached).isTrue();
        assertThat(body.get()).isEqualTo("hello");
        assertThat(response.getStatus()).isEqualTo(200);
    }

    /// cid 级配额与用户总配额同时生效：用户总额还有余量时，单个 cid 也不能越线（issue #36）。
    @Test
    void rejectsBodyThatExceedsTheCidQuotaWith507() throws Exception {
        authenticateAs("alice@example.com");
        QuotaLimits limits = new QuotaLimits() {
            @Override
            public long maxObjectBytes() {
                return 16L;
            }

            @Override
            public long maxUserBytes(String userId) {
                return 100L;
            }

            @Override
            public long maxCidBytes(String userId, String cid) {
                return "work".equals(cid) ? 9L : 100L;
            }
        };
        UserByteUsage usage = new UserByteUsage() {
            @Override
            public long usedBytes(String username) {
                return 0L;
            }

            @Override
            public long usedCidBytes(String username, String cid) {
                return "work".equals(cid) ? 5L : 0L;
            }
        };
        QuotaFilter filter = new QuotaFilter(properties(), usage, new ObjectMapper(), limits);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/work/slots/a");
        request.setContent("0123456789".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(507);
        assertThat(response.getContentAsString()).contains("quota_exceeded").contains("cid");
    }

    @Test
    void cidQuotaIsPerCidAndDoesNotAffectAnotherCid() throws Exception {
        authenticateAs("alice@example.com");
        QuotaLimits limits = new QuotaLimits() {
            @Override
            public long maxObjectBytes() {
                return 16L;
            }

            @Override
            public long maxUserBytes(String userId) {
                return 100L;
            }

            @Override
            public long maxCidBytes(String userId, String cid) {
                return "work".equals(cid) ? 9L : 100L;
            }
        };
        UserByteUsage usage = new UserByteUsage() {
            @Override
            public long usedBytes(String username) {
                return 0L;
            }

            @Override
            public long usedCidBytes(String username, String cid) {
                return "work".equals(cid) ? 5L : 0L;
            }
        };
        QuotaFilter filter = new QuotaFilter(properties(), usage, new ObjectMapper(), limits);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/personal/slots/a");
        request.setContent("0123456789".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(200);
    }

    /// 动态上限每次请求都从 QuotaLimits 读：管理员改完上限后无需重启立即生效。
    @Test
    void readsTheEffectiveLimitsOnEveryRequest() throws Exception {
        authenticateAs("alice@example.com");
        properties().setMaxObjectBytes(16);
        AtomicReference<Long> cidLimit = new AtomicReference<>(9L);
        QuotaLimits limits = new QuotaLimits() {
            @Override
            public long maxObjectBytes() {
                return 16L;
            }

            @Override
            public long maxUserBytes(String userId) {
                return 100L;
            }

            @Override
            public long maxCidBytes(String userId, String cid) {
                return cidLimit.get();
            }
        };
        QuotaFilter filter = new QuotaFilter(properties(), username -> 0L, new ObjectMapper(), limits);
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/dp/v1/clients/work/slots/a");
        request.setContent("0123456789".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse rejected = new MockHttpServletResponse();
        filter.doFilter(request, rejected, new MockFilterChain());
        assertThat(rejected.getStatus()).isEqualTo(507);

        cidLimit.set(100L);
        MockHttpServletRequest retry = new MockHttpServletRequest("PUT", "/dp/v1/clients/work/slots/a");
        retry.setContent("0123456789".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse allowed = new MockHttpServletResponse();
        filter.doFilter(retry, allowed, new MockFilterChain());
        assertThat(allowed.getStatus()).isEqualTo(200);
    }

    @Test
    void allowsReadsThrough() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> Long.MAX_VALUE / 2);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/alice/slots"), response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(200);
    }

    /// 模拟 chunked 请求：请求体有内容，但长度未知（`Content-Length` 缺失）。
    private static final class ChunkedRequest extends MockHttpServletRequest {

        ChunkedRequest(String method, String uri, byte[] content) {
            super(method, uri);
            setContent(content);
        }

        @Override
        public long getContentLengthLong() {
            return -1L;
        }

        @Override
        public int getContentLength() {
            return -1;
        }
    }
}
