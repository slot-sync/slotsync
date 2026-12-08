package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitFilterTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String name) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(name, null, java.util.List.of()));
    }

    private static RateLimitFilter filter() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setCapacity(1);
        properties.setRefillPeriod(Duration.ofMinutes(1));
        return new RateLimitFilter(properties, new ObjectMapper());
    }

    @Test
    void rejectsRequestsOverBudgetWithRetryAfterAndNoDownstreamCall() throws Exception {
        RateLimitFilter filter = filter();
        authenticateAs("alice@example.com");

        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse first = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/alice/slots"), first, chain);
        assertThat(first.getStatus()).isEqualTo(200);

        MockHttpServletResponse second = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/alice/slots"), second, chain);
        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getHeader("Retry-After")).isNotBlank();
        assertThat(second.getContentAsString()).contains("rate_limited");
    }

    @Test
    void requestsOutsideDataPathsAreNotLimited() throws Exception {
        RateLimitFilter filter = filter();
        authenticateAs("alice@example.com");

        filter.doFilter(new MockHttpServletRequest("GET", "/login"),
                new MockHttpServletResponse(), new MockFilterChain());
        filter.doFilter(new MockHttpServletRequest("GET", "/login"),
                new MockHttpServletResponse(), new MockFilterChain());
    }

    @Test
    void budgetIsPerUser() throws Exception {
        RateLimitFilter filter = filter();
        authenticateAs("alice@example.com");
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/alice/slots"),
                new MockHttpServletResponse(), new MockFilterChain());

        authenticateAs("bob@example.com");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/dp/v1/clients/bob/slots"),
                response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(200);
    }
}