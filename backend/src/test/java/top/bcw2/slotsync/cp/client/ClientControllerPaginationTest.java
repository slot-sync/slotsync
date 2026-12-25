package top.bcw2.slotsync.cp.client;

import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import top.bcw2.slotsync.cp.ApiExceptionHandler;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.oauth.QuotaLimits;

class ClientControllerPaginationTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ClientController controller = new ClientController(mock(ClientService.class),
                QuotaLimits.fixed(new QuotaProperties()),
                username -> 0L);
        this.mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("user-1", null, List.of()));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void malformedRangeIsRejectedWith400() throws Exception {
        this.mvc.perform(get("/cp/v1/clients").param("start:end", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    @Test
    void nonNumericStartIsRejectedWith400() throws Exception {
        this.mvc.perform(get("/cp/v1/clients").param("start", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    @Test
    void reversedRangeIsRejectedWith400() throws Exception {
        this.mvc.perform(get("/cp/v1/clients").param("start:end", "20:10"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    @Test
    void validRangeIsAccepted() throws Exception {
        this.mvc.perform(get("/cp/v1/clients").param("start:end", "0:10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }
}
