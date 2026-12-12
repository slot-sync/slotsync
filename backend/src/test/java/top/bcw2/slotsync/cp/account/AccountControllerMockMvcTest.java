package top.bcw2.slotsync.cp.account;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.ApiExceptionHandler;
import top.bcw2.slotsync.cp.session.SessionService;

/// `POST/GET/PUT/DELETE /cp/v1/account` 的 HTTP 层契约（control-plane-v1.md §2、§5）。
class AccountControllerMockMvcTest {

    private final AccountService accounts = mock(AccountService.class);

    private final SessionService sessions = mock(SessionService.class);

    private final SessionEstablisher establisher = mock(SessionEstablisher.class);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders
                .standaloneSetup(new AccountController(this.accounts, this.sessions, this.establisher))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void registerReturnsTheUserIdAndVerificationState() throws Exception {
        when(this.accounts.register("a@b.c", "password123"))
                .thenReturn(new UserAccount("u1", "a@b.c", "hash", Instant.now(), true, Instant.now(),
                        UserAccount.TotpState.none()));

        this.mvc.perform(post("/cp/v1/account/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.user_id").value("u1"))
                .andExpect(jsonPath("$.email_verified").value(true));
    }

    @Test
    void aDuplicateEmailIs409() throws Exception {
        when(this.accounts.register(any(), any()))
                .thenThrow(ApiException.conflict("email already registered"));

        this.mvc.perform(post("/cp/v1/account/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"));
    }

    @Test
    void loginReturnsTheUserId() throws Exception {
        when(this.accounts.authenticate("a@b.c", "password123", null))
                .thenReturn(UsernamePasswordAuthenticationToken.authenticated("u1", null, List.of()));
        when(this.accounts.require("u1"))
                .thenReturn(new UserAccount("u1", "a@b.c", "hash", Instant.now()));

        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value("u1"))
                .andExpect(jsonPath("$.email_verified").value(true));
    }

    /// 待验证账号照样能登录、照样拿到会话；限制在资源请求上，不在凭证获取上。
    @Test
    void aPendingAccountLogsInButSaysSo() throws Exception {
        when(this.accounts.authenticate("a@b.c", "password123", null))
                .thenReturn(UsernamePasswordAuthenticationToken.authenticated("u1", null, List.of()));
        when(this.accounts.require("u1"))
                .thenReturn(new UserAccount("u1", "a@b.c", "hash", Instant.now(), false, null,
                        UserAccount.TotpState.none()));

        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value("u1"))
                .andExpect(jsonPath("$.email_verified").value(false));
    }

    @Test
    void aLockedAccountIs423() throws Exception {
        when(this.accounts.authenticate(any(), any(), any()))
                .thenThrow(ApiException.locked("too many failed attempts"));

        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.error").value("login_locked"));
    }

    @Test
    void aMissingTotpCodeIs401TotpRequired() throws Exception {
        when(this.accounts.authenticate(any(), any(), isNull()))
                .thenThrow(ApiException.totpRequired("totp code is required"));

        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"password123\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("totp_required"));
    }

    @Test
    void wrongCredentialsAre401() throws Exception {
        when(this.accounts.authenticate(any(), any(), any()))
                .thenThrow(ApiException.unauthorized("invalid email or password"));

        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.c\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void aMalformedBodyIs400() throws Exception {
        this.mvc.perform(post("/cp/v1/account/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    /// 没有登录态就访问当前用户 → 401，而不是 NPE 或 500。
    @Test
    void meWithoutASessionIs401() throws Exception {
        this.mvc.perform(get("/cp/v1/account/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void meReturnsTheAccount() throws Exception {
        when(this.accounts.require("u1"))
                .thenReturn(new UserAccount("u1", "a@b.c", "hash", Instant.parse("2026-12-09T10:00:00Z")));
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("u1", null, List.of()));

        this.mvc.perform(get("/cp/v1/account/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value("u1"))
                .andExpect(jsonPath("$.email").value("a@b.c"))
                .andExpect(jsonPath("$.email_verified").value(true))
                .andExpect(jsonPath("$.totp_enabled").value(false));
    }

    @Test
    void deletingTheAccountIs200() throws Exception {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("u1", null, List.of()));

        this.mvc.perform(delete("/cp/v1/account")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"password123\"}"))
                .andExpect(status().isOk());
        org.mockito.Mockito.verify(this.accounts).deleteAccount(eq("u1"), eq("password123"));
    }
}
