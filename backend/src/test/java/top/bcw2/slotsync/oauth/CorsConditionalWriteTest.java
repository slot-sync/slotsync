package top.bcw2.slotsync.oauth;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/// issue #68：跨域预检必须接受条件写用的 `If-Match`（以及已有的 `If-None-Match`）。
class CorsConditionalWriteTest {

    @RestController
    static class ProbeController {
        @PutMapping("/dp/v1/clients/{cid}/slots/{sid}")
        ResponseEntity<Void> put() {
            return ResponseEntity.ok().build();
        }

        @GetMapping("/dp/v1/clients/{cid}/slots/{sid}/patch")
        ResponseEntity<Void> patch() {
            return ResponseEntity.ok()
                    .header("X-Encoding", "full")
                    .header("X-Value-Version", "1:2")
                    .build();
        }

        @GetMapping("/dp/v1/clients/{cid}/slots/{sid}/checkpoint")
        ResponseEntity<Void> checkpoint() {
            return ResponseEntity.ok()
                    .header("X-Version", "1:1")
                    .build();
        }

        @DeleteMapping("/dp/v1/clients/{cid}/slots/{sid}")
        ResponseEntity<Void> delete() {
            return ResponseEntity.noContent().build();
        }
    }

    @Test
    void dataPlaneResponsesExposeDeltaVersionAndRateLimitHeaders() throws Exception {
        // issue #89：跨域浏览器只能读到 Access-Control-Expose-Headers 列出的自定义头，
        // 漏暴露 X-Version / X-Encoding / X-Value-Version 会让 SDK 增量读得到 0:0 并静默跳过订阅回调。
        CorsConfigurationSource source = new OAuthServerConfiguration().corsConfigurationSource();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilters(new CorsFilter(source))
                .build();

        for (String path : new String[] {
                "/dp/v1/clients/c1/slots/s1/patch",
                "/dp/v1/clients/c1/slots/s1/checkpoint" }) {
            MvcResult result = mvc.perform(get(path)
                            .header("Origin", "https://playground.example"))
                    .andReturn();

            assertEquals(200, result.getResponse().getStatus());
            String exposedHeader = result.getResponse().getHeader("Access-Control-Expose-Headers");
            assertNotNull(exposedHeader);
            Set<String> exposed = Arrays.stream(exposedHeader.split(","))
                    .map(String::trim)
                    .map(String::toLowerCase)
                    .collect(Collectors.toSet());
            for (String required : new String[] {
                    "etag", "location", "retry-after",
                    "x-version", "x-incarnation",
                    "x-encoding", "x-base-version", "x-value-version" }) {
                assertTrue(exposed.contains(required),
                        "expected Access-Control-Expose-Headers to contain " + required + ", got: " + exposedHeader);
            }
        }
    }

    @Test
    void preflightAllowsIfMatchAndIfNoneMatchForWrites() throws Exception {
        CorsConfigurationSource source = new OAuthServerConfiguration().corsConfigurationSource();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProbeController())
                .addFilters(new CorsFilter(source))
                .build();

        for (String method : new String[] { "PUT", "DELETE" }) {
            MvcResult result = mvc.perform(options("/dp/v1/clients/c1/slots/s1")
                            .header("Origin", "https://app.example")
                            .header("Access-Control-Request-Method", method)
                            .header("Access-Control-Request-Headers", "If-Match, If-None-Match"))
                    .andReturn();

            assertEquals(200, result.getResponse().getStatus());
            String allowed = result.getResponse().getHeader("Access-Control-Allow-Headers");
            assertNotNull(allowed);
            String lower = allowed.toLowerCase();
            assertTrue(lower.contains("if-match"));
            assertTrue(lower.contains("if-none-match"));
        }
    }
}
