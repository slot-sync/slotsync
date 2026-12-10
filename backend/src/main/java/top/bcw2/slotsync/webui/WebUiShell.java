package top.bcw2.slotsync.webui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

/// WebUI 单页应用外壳：把前端构建产物（`frontend/dist` → classpath `static/`）当作页面发出去。
///
/// 后端在没有前端产物时仍然可用：确认页回退服务端直出 HTML（{@code ConsentPageRenderer}），
/// 登录页回退一张提示页；前端产物打进 jar 后同一个 URL 直接变成 SPA。
@Component
public class WebUiShell {

    /// 前端构建产物入口（Vite 输出的 `index.html`）。
    static final String INDEX_LOCATION = "classpath:/static/index.html";

    private final ResourceLoader resourceLoader;

    private volatile String indexHtml;

    public WebUiShell(ResourceLoader resourceLoader) {
        this.resourceLoader = resourceLoader;
    }

    /// 是否已有前端构建产物。
    public boolean available() {
        return load() != null;
    }

    /// SPA 外壳 HTML；没有产物时返回 null。
    public String html() {
        return load();
    }

    private String load() {
        String cached = this.indexHtml;
        if (cached != null) {
            return cached;
        }
        Resource resource = this.resourceLoader.getResource(INDEX_LOCATION);
        if (!resource.exists()) {
            return null;
        }
        try (InputStream input = resource.getInputStream()) {
            cached = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return null;
        }
        this.indexHtml = cached;
        return cached;
    }
}
