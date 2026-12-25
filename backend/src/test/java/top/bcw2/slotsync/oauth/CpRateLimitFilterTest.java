package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/// 控制面限流与数据面限流必须是两套独立预算（issue #48）。
class CpRateLimitFilterTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String name) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(name, null, List.of()));
    }

    private static RateLimitFilter dpFilter() {
        RateLimitProperties properties = new RateLimitProperties();
        properties.setCapacity(1);
        properties.setRefillPeriod(Duration.ofMinutes(1));
        return new RateLimitFilter(properties, new ObjectMapper());
    }

    private static RateLimitFilter cpFilter() {
        CpRateLimitProperties properties = new CpRateLimitProperties();
        properties.setCapacity(1);
        properties.setRefillPeriod(Duration.ofMinutes(1));
        return new RateLimitFilter(properties.getCapacity(), properties.getRefillPeriod(), new ObjectMapper(), "/cp/");
    }

    private static MockHttpServletResponse call(RateLimitFilter filter, String path) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", path), response, new MockFilterChain());
        return response;
    }

    @Test
    void controlPlaneOverBudgetYields429WithRetryAfterAndRateLimitedCode() throws Exception {
        authenticateAs("alice@example.com");
        RateLimitFilter cp = cpFilter();
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(200);

        MockHttpServletResponse rejected = call(cp, "/cp/v1/sessions");
        assertThat(rejected.getStatus()).isEqualTo(429);
        assertThat(rejected.getHeader("Retry-After")).isNotBlank();
        assertThat(rejected.getContentAsString()).contains("rate_limited");
    }

    @Test
    void controlPlaneDoesNotConsumeTheDataPlaneBudget() throws Exception {
        authenticateAs("alice@example.com");
        RateLimitFilter dp = dpFilter();
        RateLimitFilter cp = cpFilter();

        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(200);
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(429);
        // cp 已耗尽，但 dp 自己的一份额度还在。
        assertThat(call(dp, "/dp/v1/clients/alice/slots").getStatus()).isEqualTo(200);
        assertThat(call(dp, "/dp/v1/clients/alice/slots").getStatus()).isEqualTo(429);
    }

    @Test
    void dataPlaneDoesNotConsumeTheControlPlaneBudget() throws Exception {
        authenticateAs("alice@example.com");
        RateLimitFilter dp = dpFilter();
        RateLimitFilter cp = cpFilter();

        assertThat(call(dp, "/dp/v1/clients/alice/slots").getStatus()).isEqualTo(200);
        assertThat(call(dp, "/dp/v1/clients/alice/slots").getStatus()).isEqualTo(429);
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(200);
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(429);
    }

    @Test
    void eachBudgetIsPerUser() throws Exception {
        authenticateAs("alice@example.com");
        RateLimitFilter cp = cpFilter();
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(200);

        authenticateAs("bob@example.com");
        assertThat(call(cp, "/cp/v1/sessions").getStatus()).isEqualTo(200);
    }
}
