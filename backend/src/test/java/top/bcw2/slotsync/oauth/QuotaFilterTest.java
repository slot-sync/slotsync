package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;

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

    @Test
    void allowsReadsAndChunkedWritesThrough() throws Exception {
        authenticateAs("alice@example.com");
        QuotaFilter filter = filter(properties(), username -> Long.MAX_VALUE / 2);
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/alice/slots"),
                new MockHttpServletResponse(), new MockFilterChain());
        // chunked 请求（长度未知）放行，由数据面在写入过程中截断
        filter.doFilter(new MockHttpServletRequest("PUT", "/dp/v1/clients/alice/slots/a"),
                new MockHttpServletResponse(), new MockFilterChain());
    }
}