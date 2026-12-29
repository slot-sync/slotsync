package top.bcw2.slotsync.webui;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/// 页面入口路由（登录/注册、控制台、账号自助页）都下发同一份 SPA 外壳；
/// 没有前端产物时退回服务端直出（登录页出表单，其余路径出提示页）。
class WebUiControllerTest {

    private final WebUiShell shell = mock(WebUiShell.class);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        this.mvc = MockMvcBuilders.standaloneSetup(new WebUiController(this.shell)).build();
    }

    @Test
    void pageRoutesServeTheSameShell() throws Exception {
        when(this.shell.html()).thenReturn("<!doctype html><html><body>spa</body></html>");

        for (String path : new String[] { "/", "/login", "/register", "/dashboard", "/policy", "/forgot-password",
                "/reset-password", "/verify-email", "/verify-email-change" }) {
            this.mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                    .andExpect(content().string("<!doctype html><html><body>spa</body></html>"));
        }
    }

    @Test
    void withoutAFrontendBuildThePlaceholderPageIsServed() throws Exception {
        when(this.shell.html()).thenReturn(null);

        this.mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("当前部署没有前端构建产物")));
    }

    @Test
    void withoutAFrontendBuildTheLoginPageFallsBackToAServerSideForm() throws Exception {
        when(this.shell.html()).thenReturn(null);

        this.mvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(Matchers.containsString("<form method=\"post\" action=\"/login\">")))
                .andExpect(content().string(Matchers.containsString("name=\"username\"")))
                .andExpect(content().string(Matchers.containsString("name=\"password\"")));
    }

    @Test
    void theFallbackLoginFormCarriesTheCsrfToken() throws Exception {
        when(this.shell.html()).thenReturn(null);
        CsrfToken token = new DefaultCsrfToken("masked-token", "_csrf");

        this.mvc.perform(get("/login").requestAttr(CsrfToken.class.getName(), token))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("name=\"_csrf\" value=\"masked-token\"")));
    }

    /// 最小 CSRF 令牌实现：只需要类型与取值。
    private record DefaultCsrfToken(String token, String parameterName) implements CsrfToken {

        @Override
        public String getToken() {
            return this.token;
        }

        @Override
        public String getHeaderName() {
            return "X-CSRF-TOKEN";
        }

        @Override
        public String getParameterName() {
            return this.parameterName;
        }
    }
}
