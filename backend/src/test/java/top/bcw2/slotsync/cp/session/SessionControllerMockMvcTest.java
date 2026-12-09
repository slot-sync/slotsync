package top.bcw2.slotsync.cp.session;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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

/// `GET/DELETE /cp/v1/sessions` 的 HTTP 层契约（control-plane-v1.md §3、§5）。
class SessionControllerMockMvcTest {

    private final SessionService sessions = mock(SessionService.class);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.standaloneSetup(new SessionController(this.sessions))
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
    void listReturnsTheSessionsAndTheTotal() throws Exception {
        when(this.sessions.list("user-1")).thenReturn(List.of(new SessionService.SessionInfo(
                "s1", "2026-12-09T10:00:00Z", "2026-12-09T11:00:00Z", "curl")));

        this.mvc.perform(get("/cp/v1/sessions").param("start:end", "0:1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessions.length()").value(1))
                .andExpect(jsonPath("$.sessions[0].id").value("s1"))
                .andExpect(jsonPath("$.sessions[0].created_at").value("2026-12-09T10:00:00Z"))
                .andExpect(jsonPath("$.sessions[0].last_used_at").value("2026-12-09T11:00:00Z"))
                .andExpect(jsonPath("$.sessions[0].user_agent").value("curl"))
                .andExpect(jsonPath("$.total").value(1));
    }

    /// 缺省 start:end 时按协议只回总条目数（control-plane-v1.md §6）。
    @Test
    void listWithoutPaginationOnlyReportsTheTotal() throws Exception {
        when(this.sessions.list("user-1")).thenReturn(List.of(new SessionService.SessionInfo(
                "s1", "2026-12-09T10:00:00Z", "2026-12-09T11:00:00Z", "curl")));

        this.mvc.perform(get("/cp/v1/sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessions.length()").value(0))
                .andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void malformedRangeIsRejectedWith400() throws Exception {
        this.mvc.perform(get("/cp/v1/sessions").param("start:end", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    @Test
    void revokingAnUnknownSessionIs404() throws Exception {
        when(this.sessions.revoke("user-1", "missing")).thenReturn(false);

        this.mvc.perform(delete("/cp/v1/sessions/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void revokingASessionIs204() throws Exception {
        when(this.sessions.revoke(eq("user-1"), eq("s1"))).thenReturn(true);

        this.mvc.perform(delete("/cp/v1/sessions/s1"))
                .andExpect(status().isNoContent());
    }
}
