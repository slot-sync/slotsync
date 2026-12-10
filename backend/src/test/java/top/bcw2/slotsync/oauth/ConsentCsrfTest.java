package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

/// 确认页的 CSRF 闭环：页面里渲染的令牌必须能被**真实的** `CsrfFilter` 校验通过。
///
/// 用生产同款 `CsrfFilter` + `HttpSessionCsrfTokenRepository` + `XorCsrfTokenRequestAttributeHandler`
/// （Spring Security 7 的默认配置）跑，避免"自己渲染自己解析"的假闭环；
/// 缺令牌的提交必须在到达业务之前就被挡掉。
class ConsentCsrfTest {

    private final CsrfFilter filter = new CsrfFilter(new HttpSessionCsrfTokenRepository());

    private final ConsentPageRenderer renderer = new ConsentPageRenderer("/oauth2/consent");

    ConsentCsrfTest() {
        this.filter.setRequestHandler(new XorCsrfTokenRequestAttributeHandler());
    }

    @Test
    void tokenRenderedOnConsentPagePassesCsrfFilter() throws Exception {
        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/oauth2/consent");
        String[] token = new String[1];

        this.filter.doFilter(get, new MockHttpServletResponse(), (request, response) -> {
            token[0] = CsrfTokens.resolve((HttpServletRequest) request);
            String html = this.renderer.render("webui", "SlotSync WebUI",
                    List.of(new ConsentService.CidPermission("alice", true, false, false, false)),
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
}
