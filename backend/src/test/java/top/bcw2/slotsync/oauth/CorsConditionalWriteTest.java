package top.bcw2.slotsync.oauth;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/// issue #68：跨域预检必须接受条件写用的 `If-Match`（以及已有的 `If-None-Match`）。
class CorsConditionalWriteTest {

    @RestController
    static class ProbeController {
        @PutMapping("/dp/v1/clients/{cid}/slots/{sid}")
        ResponseEntity<Void> put() {
            return ResponseEntity.ok().build();
        }

        @DeleteMapping("/dp/v1/clients/{cid}/slots/{sid}")
        ResponseEntity<Void> delete() {
            return ResponseEntity.noContent().build();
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
