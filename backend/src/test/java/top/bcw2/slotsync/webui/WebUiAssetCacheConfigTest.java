package top.bcw2.slotsync.webui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import jakarta.servlet.ServletContext;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

/// 带内容哈希的 `/assets/**` 必须发出一年的 `immutable` 缓存头；
/// 页面外壳（`/`、`/login` 等）由 `WebUiController` 显式 `no-store`，不归这条 handler。
class WebUiAssetCacheConfigTest {

    private final ServletContext servletContext = mock(ServletContext.class);

    /// `ResourceHandlerRegistry#getHandlerMapping` 是 protected，借子类取出来做黑盒请求。
    private static final class ExposedRegistry extends ResourceHandlerRegistry {

        ExposedRegistry(ApplicationContext context, ServletContext servletContext) {
            super(context, servletContext);
        }

        AbstractHandlerMapping handlerMapping() {
            return getHandlerMapping();
        }
    }

    private AbstractHandlerMapping handlerMapping() {
        ApplicationContext context = new StaticApplicationContext();
        ExposedRegistry registry = new ExposedRegistry(context, this.servletContext);
        new WebUiAssetCacheConfig().addResourceHandlers(registry);
        AbstractHandlerMapping mapping = registry.handlerMapping();
        mapping.setApplicationContext(context);
        return mapping;
    }

    @Test
    void hashedAssetsAreServedWithAYearLongImmutableCacheControl() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/assets/app-abc123.js");
        HandlerExecutionChain chain = this.handlerMapping().getHandler(request);

        assertThat(chain).isNotNull();
        assertThat(chain.getHandler()).isInstanceOf(ResourceHttpRequestHandler.class);
        ResourceHttpRequestHandler handler = (ResourceHttpRequestHandler) chain.getHandler();
        assertThat(handler.getCacheControl().getHeaderValue())
                .isEqualTo("max-age=31536000, public, immutable");

        MockHttpServletResponse response = new MockHttpServletResponse();
        // DispatcherServlet 会先跑链上拦截器（把命中模式与模式内路径挂到请求上）再调 handler。
        for (HandlerInterceptor interceptor : chain.getInterceptorList()) {
            interceptor.preHandle(request, response, handler);
        }
        handler.handleRequest(request, response);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("max-age=31536000, public, immutable");
    }

    @Test
    void nonAssetPathsAreNotClaimedByTheAssetHandler() throws Exception {
        AbstractHandlerMapping mapping = this.handlerMapping();

        assertThat(mapping.getHandler(new MockHttpServletRequest("GET", "/index.html"))).isNull();
        assertThat(mapping.getHandler(new MockHttpServletRequest("GET", "/"))).isNull();
    }
}
