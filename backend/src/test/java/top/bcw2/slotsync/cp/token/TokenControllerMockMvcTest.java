package top.bcw2.slotsync.cp.token;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import top.bcw2.slotsync.cp.ApiExceptionHandler;

/// `GET/DELETE /cp/v1/tokens` 的 HTTP 层契约（control-plane-v1.md §3、§5）。
class TokenControllerMockMvcTest {

    private final TokenRepository tokens = mock(TokenRepository.class);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.standaloneSetup(new TokenController(this.tokens))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("user-1", null, List.of()));
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static TokenRepository.TokenRow row(String id, Instant lastUsedAt) {
        return row(id, lastUsedAt, null);
    }

    private static TokenRepository.TokenRow row(String id, Instant lastUsedAt, String label) {
        Instant issued = Instant.parse("2026-12-09T10:00:00Z");
        return new TokenRepository.TokenRow(id, List.of("dp.read"), issued, issued.plusSeconds(3600),
                null, null, lastUsedAt, label);
    }

    @Test
    void listReturnsTheTokenAndTheTotal() throws Exception {
        when(this.tokens.listActive(eq("user-1"), any()))
                .thenReturn(List.of(row("t1", Instant.parse("2026-12-09T11:00:00Z"))));

        this.mvc.perform(get("/cp/v1/tokens").param("start:end", "0:1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens.length()").value(1))
                .andExpect(jsonPath("$.tokens[0].id").value("t1"))
                .andExpect(jsonPath("$.tokens[0].created_at").value("2026-12-09T10:00:00Z"))
                .andExpect(jsonPath("$.tokens[0].last_used_at").value("2026-12-09T11:00:00Z"))
                .andExpect(jsonPath("$.tokens[0].scopes[0]").value("dp.read"))
                .andExpect(jsonPath("$.total").value(1));
    }

    /// 缺省 start:end 时按协议只回总条目数（数组为空，control-plane-v1.md §6）。
    @Test
    void listWithoutPaginationOnlyReportsTheTotal() throws Exception {
        when(this.tokens.listActive(eq("user-1"), any()))
                .thenReturn(List.of(row("t1", Instant.parse("2026-12-09T11:00:00Z"))));

        this.mvc.perform(get("/cp/v1/tokens"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens.length()").value(0))
                .andExpect(jsonPath("$.total").value(1));
    }

    /// 从没用过的 token 没有「最后使用」时间 → null，而不是拿签发时间糊弄。
    @Test
    void aNeverUsedTokenHasNoLastUsedAt() throws Exception {
        when(this.tokens.listActive(eq("user-1"), any())).thenReturn(List.of(row("t1", null)));

        this.mvc.perform(get("/cp/v1/tokens").param("start:end", "0:1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens[0].last_used_at").value(nullValue()));
    }

    /// 颁发 token 时带了 User-Agent → 这一行带着设备标识（issue #32 的 label 口径）。
    @Test
    void listReturnsTheDeviceLabel() throws Exception {
        String label = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) CLI/0.1.0";
        when(this.tokens.listActive(eq("user-1"), any()))
                .thenReturn(List.of(row("t1", Instant.parse("2026-12-09T11:00:00Z"), label)));

        this.mvc.perform(get("/cp/v1/tokens").param("start:end", "0:1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens[0].label").value(label));
    }

    /// 客户端没带设备标识 → null（不是空串，也不是编一个名字）。
    @Test
    void aTokenWithoutADeviceLabelHasNullLabel() throws Exception {
        when(this.tokens.listActive(eq("user-1"), any())).thenReturn(List.of(row("t1", null)));

        this.mvc.perform(get("/cp/v1/tokens").param("start:end", "0:1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokens[0].label").value(nullValue()));
    }

    /// 分页参数非法 → 400 + 统一错误体（不是 500）。
    @Test
    void malformedRangeIsRejectedWith400() throws Exception {
        this.mvc.perform(get("/cp/v1/tokens").param("start:end", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"))
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void revokingAnUnknownTokenIs404() throws Exception {
        when(this.tokens.delete("user-1", "missing")).thenReturn(false);

        this.mvc.perform(delete("/cp/v1/tokens/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void revokingATokenIs204() throws Exception {
        when(this.tokens.delete("user-1", "t1")).thenReturn(true);

        this.mvc.perform(delete("/cp/v1/tokens/t1"))
                .andExpect(status().isNoContent());
    }
}
