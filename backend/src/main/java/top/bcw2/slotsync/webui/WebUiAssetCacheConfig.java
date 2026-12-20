package top.bcw2.slotsync.webui;

import java.time.Duration;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/// WebUI 静态资源的缓存头：`frontend/dist/assets/` 下是 Vite 打出的内容哈希文件
/// （`assetsDir: 'assets'`），文件名随内容变，可以放心让浏览器缓存一年并标记 `immutable`。
///
/// 页面外壳不走这条 handler：`/`、`/login` 等路由由 [WebUiController] 下发并显式
/// `no-store`；其余静态文件（如直接请求 `/index.html`、`/favicon.ico`）仍由 Boot 默认
/// handler 提供，命中兜底安全链里 Spring Security 的默认 `no-store`。
///
/// 覆盖顺序：Spring Security 的 `HeaderWriterFilter` 在响应提交时才写头，且
/// `CacheControlHeadersWriter` 只要看到响应已有 `Cache-Control` 就整套跳过，
/// 所以这里设置的 `max-age` 会顶掉安全链默认的 `no-store`，也不会残留 `Pragma`/`Expires`。
@Configuration
public class WebUiAssetCacheConfig implements WebMvcConfigurer {

    /// 一年 + `immutable`：哈希文件名不会原地变内容。
    static final CacheControl IMMUTABLE_ONE_YEAR =
            CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable();

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/**")
                .addResourceLocations("classpath:/static/assets/")
                .setCacheControl(IMMUTABLE_ONE_YEAR);
    }
}
