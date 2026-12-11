package top.bcw2.slotsync.oauth;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import top.bcw2.slotsync.webui.WebUiShell;

/// 授权确认页的两种呈现：浏览器导航（HTML 外壳）与 WebUI 的 JSON 上下文/决策接口。
class ConsentControllerTest {

    private final ConsentService consents = mock(ConsentService.class);

    private final WebUiShell shell = mock(WebUiShell.class);

    private MockMvc mvc;

    private Authentication authentication;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.standaloneSetup(new ConsentController(this.consents, this.shell)).build();
        this.authentication = new UsernamePasswordAuthenticationToken("u1", "n/a", List.of());
        when(this.consents.authorizationEndpoint()).thenReturn("http://127.0.0.1:8080/oauth2/authorize");
    }

    @Test
    void consentJsonReturnsTheContextForTheLoggedInUser() throws Exception {
        when(this.consents.pending(eq("webui"), eq("state-1"), eq("u1"))).thenReturn(pending());

        this.mvc.perform(get("/oauth2/consent").param("client_id", "webui").param("state", "state-1")
                .header("Accept", MediaType.APPLICATION_JSON_VALUE).principal(this.authentication))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.client_id").value("webui"))
                .andExpect(jsonPath("$.client_name").value("SlotSync WebUI"))
                .andExpect(jsonPath("$.username").value("u1"))
                .andExpect(jsonPath("$.state").value("state-1"))
                .andExpect(jsonPath("$.action").value("http://127.0.0.1:8080/oauth2/authorize"))
                .andExpect(jsonPath("$.permissions[0].cid").value("alice"))
                .andExpect(jsonPath("$.permissions[0].read").value(true))
                .andExpect(jsonPath("$.permissions[0].write").value(false))
                .andExpect(jsonPath("$.permissions[0].existing").value(false))
                .andExpect(jsonPath("$.permissions[1].cid").value("bob"))
                .andExpect(jsonPath("$.permissions[1].write").value(true))
                .andExpect(jsonPath("$.permissions[1].existing").value(true));
    }

    @Test
    void consentJsonNeedsAnAuthenticatedSession() throws Exception {
        this.mvc.perform(get("/oauth2/consent").param("client_id", "webui").param("state", "state-1")
                .header("Accept", MediaType.APPLICATION_JSON_VALUE))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void browserNavigationGetsTheWebuiShell() throws Exception {
        when(this.shell.html()).thenReturn("<!doctype html><html><body>spa</body></html>");

        this.mvc.perform(get("/oauth2/consent").param("client_id", "webui").param("state", "state-1")
                .header("Accept", MediaType.TEXT_HTML_VALUE).principal(this.authentication))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string("<!doctype html><html><body>spa</body></html>"));
    }

    @Test
    void browserNavigationWithoutSessionRedirectsToLogin() throws Exception {
        this.mvc.perform(get("/oauth2/consent").param("client_id", "webui").param("state", "state-1")
                .header("Accept", MediaType.TEXT_HTML_VALUE))
                .andExpect(status().isFound())
                .andExpect(header().string("Location",
                        org.hamcrest.Matchers.containsString("/login?continue=%2Foauth2%2Fconsent")));
    }

    @Test
    void approveReturnsTheAuthorizeFormFields() throws Exception {
        when(this.consents.approve(eq("webui"), eq("state-1"), any(), eq("{\"v\":1}"), eq("u1")))
                .thenReturn(new ConsentService.Approval(Set.of("client:alice:read", "openid"),
                        List.of("alice"), List.of()));

        this.mvc.perform(post("/oauth2/consent").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision":"approve","client_id":"webui","state":"state-1",
                         "scopes":["client:alice:read"],"policy":"{\\"v\\":1}"}
                        """)
                .requestAttr(CsrfToken.class.getName(),
                        new DefaultCsrfToken("X-CSRF-TOKEN", CsrfTokens.PARAMETER_NAME, "csrf-token"))
                .principal(this.authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("approve"))
                .andExpect(jsonPath("$.action").value("http://127.0.0.1:8080/oauth2/authorize"))
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.fields.client_id").value("webui"))
                .andExpect(jsonPath("$.fields.state").value("state-1"))
                .andExpect(jsonPath("$.fields.scope",
                        org.hamcrest.Matchers.containsInAnyOrder("client:alice:read", "openid")))
                .andExpect(jsonPath("$.fields._csrf").value("csrf-token"))
                .andExpect(jsonPath("$.created_cids",
                        org.hamcrest.Matchers.contains("alice")))
                .andExpect(jsonPath("$.existing_cids",
                        org.hamcrest.Matchers.empty()));
    }

    @Test
    void denyReturnsTheRedirectBackToTheClient() throws Exception {
        when(this.consents.deny("webui", "state-1")).thenReturn("http://127.0.0.1:5173/cb?error=access_denied");

        this.mvc.perform(post("/oauth2/consent").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision":"deny","client_id":"webui","state":"state-1"}
                        """)
                .principal(this.authentication))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("deny"))
                .andExpect(jsonPath("$.redirect").value("http://127.0.0.1:5173/cb?error=access_denied"));

        verify(this.consents).deny("webui", "state-1");
    }

    @Test
    void unknownDecisionIsRejected() throws Exception {
        this.mvc.perform(post("/oauth2/consent").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision":"maybe","client_id":"webui","state":"state-1"}
                        """)
                .principal(this.authentication))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"));
    }

    @Test
    void decisionNeedsAnAuthenticatedSession() throws Exception {
        this.mvc.perform(post("/oauth2/consent").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision":"approve","client_id":"webui","state":"state-1","scopes":["client:alice:read"]}
                        """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    private static ConsentService.Pending pending() {
        return new ConsentService.Pending("webui", "SlotSync WebUI", "u1", "state-1",
                List.of(new ConsentService.CidPermission("alice", true, false, false, false, false),
                        new ConsentService.CidPermission("bob", true, true, true, false, true)),
                Set.of("client:alice:read"), "{\"v\":1}", "http://127.0.0.1:5173/cb");
    }
}
