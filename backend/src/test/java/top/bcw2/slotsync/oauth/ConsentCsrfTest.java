package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

/// 确认页的 CSRF 闭环：页面里渲染的令牌必须能被**真实的** `CsrfFilter` 校验通过。
///
/// 用生产同款 `CsrfFilter` + `HttpSessionCsrfTokenRepository` + `CsrfTokens.requestHandler()`
/// （Spring Security 7 的默认配置）跑，避免"自己渲染自己解析"的假闭环；
/// 缺令牌的提交必须在到达业务之前就被挡掉。
class ConsentCsrfTest {

    private final CsrfFilter filter = new CsrfFilter(new HttpSessionCsrfTokenRepository());

    private final ConsentPageRenderer renderer = new ConsentPageRenderer("/oauth2/consent");

    ConsentCsrfTest() {
        this.filter.setRequestHandler(CsrfTokens.requestHandler());
    }

    @Test
    void tokenRenderedOnConsentPagePassesCsrfFilter() throws Exception {
        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/oauth2/consent");
        String[] token = new String[1];

        this.filter.doFilter(get, new MockHttpServletResponse(), (request, response) -> {
            token[0] = CsrfTokens.resolve((HttpServletRequest) request);
            String html = this.renderer.render("webui", "SlotSync WebUI",
                    List.of(new ConsentService.CidPermission("alice", true, false, false, false, false)),
                    Set.of(), "alice@example.com", "state-1", null, token[0]);
            assertThat(html).contains("name=\"_csrf\" value=\"" + token[0] + "\"");
        });

        assertThat(token[0]).isNotBlank();

        MockHttpServletRequest post = new MockHttpServletRequest("POST", "/oauth2/consent");
        post.setSession(get.getSession(false));
        post.setParameter("_csrf", token[0]);
        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse postResponse = new MockHttpServletResponse();
        this.filter.doFilter(post, postResponse, (request, response) -> reached.set(true));

        assertThat(reached).isTrue();
        assertThat(postResponse.getStatus()).isEqualTo(200);
    }

    @Test
    void tokenHandedToTheWebuiInTheHeaderPassesCsrfFilter() throws Exception {
        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/oauth2/consent");
        String[] token = new String[1];
        this.filter.doFilter(get, new MockHttpServletResponse(),
                (request, response) -> token[0] = CsrfTokens.resolve((HttpServletRequest) request));

        MockHttpServletRequest post = new MockHttpServletRequest("POST", "/oauth2/consent");
        post.setSession(get.getSession(false));
        post.addHeader("X-CSRF-TOKEN", token[0]);
        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse postResponse = new MockHttpServletResponse();
        this.filter.doFilter(post, postResponse, (request, response) -> reached.set(true));

        assertThat(reached).isTrue();
        assertThat(postResponse.getStatus()).isEqualTo(200);
    }

    @Test
    void consentPostWithoutTokenIsRejected() throws Exception {
        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/oauth2/consent");
        this.filter.doFilter(get, new MockHttpServletResponse(),
                (request, response) -> CsrfTokens.resolve((HttpServletRequest) request));

        MockHttpServletRequest post = new MockHttpServletRequest("POST", "/oauth2/consent");
        post.setSession(get.getSession(false));
        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse postResponse = new MockHttpServletResponse();
        this.filter.doFilter(post, postResponse, (request, response) -> reached.set(true));

        assertThat(reached).isFalse();
        assertThat(postResponse.getStatus()).isEqualTo(403);
    }

    @Test
    void cookieRepositoryAcceptsTheWebuiHeaderAndTheAuthorizeFormToken() throws Exception {
        CsrfFilter cookieFilter = new CsrfFilter(CsrfTokens.cookieTokenRepository());
        cookieFilter.setRequestHandler(CsrfTokens.requestHandler());
        Cookie cookie = new Cookie("XSRF-TOKEN", "cookie-token");

        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/oauth2/consent");
        get.setCookies(cookie);
        String[] consentToken = new String[1];
        cookieFilter.doFilter(get, new MockHttpServletResponse(),
                (request, response) -> consentToken[0] = CsrfTokens.resolve((HttpServletRequest) request));
        assertThat(consentToken[0]).isNotBlank();

        // WebUI 的 JSON 提交：请求头 X-CSRF-TOKEN 带确认上下文里的掩码令牌。
        MockHttpServletRequest post = new MockHttpServletRequest("POST", "/oauth2/consent");
        post.setCookies(cookie);
        post.addHeader(CsrfTokens.HEADER_NAME, consentToken[0]);
        String[] authorizeToken = new String[1];
        AtomicBoolean reached = new AtomicBoolean();
        MockHttpServletResponse postResponse = new MockHttpServletResponse();
        cookieFilter.doFilter(post, postResponse, (request, response) -> {
            reached.set(true);
            authorizeToken[0] = CsrfTokens.resolve((HttpServletRequest) request);
        });
        assertThat(reached).isTrue();
        assertThat(postResponse.getStatus()).isEqualTo(200);
        assertThat(authorizeToken[0]).isNotBlank();

        // 批准后浏览器把返回的 _csrf 放进表单，POST /oauth2/authorize 也必须通过。
        MockHttpServletRequest authorize = new MockHttpServletRequest("POST", "/oauth2/authorize");
        authorize.setCookies(cookie);
        authorize.setParameter("_csrf", authorizeToken[0]);
        AtomicBoolean authorizeReached = new AtomicBoolean();
        MockHttpServletResponse authorizeResponse = new MockHttpServletResponse();
        cookieFilter.doFilter(authorize, authorizeResponse, (request, response) -> authorizeReached.set(true));
        assertThat(authorizeReached).isTrue();
        assertThat(authorizeResponse.getStatus()).isEqualTo(200);
    }
}
