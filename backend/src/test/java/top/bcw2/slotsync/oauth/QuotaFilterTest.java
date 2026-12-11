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
