package top.bcw2.slotsync.webui;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/// WebUI 入口：把 `/`、`/login`、`/register`、控制台与策略编辑页等交给前端单页应用。
///
/// 登录/注册页与 OAuth 授权页是同一个前端应用（`frontend/`）：授权确认页由
/// {@link top.bcw2.slotsync.oauth.ConsentController} 在同路径下发同一份外壳。
/// 前端构建产物缺失时（后端单独部署）退回服务端直出：登录页出一张表单
/// （`POST /login` 交给表单登录链），授权确认另有回退页，都不依赖前端。
@RestController
public class WebUiController {

    private final WebUiShell shell;

    public WebUiController(WebUiShell shell) {
        this.shell = shell;
    }

    /// 邮件里的链接也落在同一份外壳上（邮箱验证、改邮箱、重置密码）。
    /// 这些页面由前端读 `location.search` 里的 `token` 参数自己完成请求。
    /// `/policy` 是独立策略编辑页（#108），也必须显式映射到 SPA 外壳。
    @GetMapping(path = { "/", "/login", "/register", "/forgot-password", "/reset-password", "/verify-email",
            "/verify-email-change", "/dashboard", "/policy" }, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> index(HttpServletRequest request) {
        String html = this.shell.html();
        if (html != null) {
            return html(HttpStatus.OK, html);
        }
        if ("/login".equals(request.getRequestURI())) {
            return html(HttpStatus.OK, loginPage(request));
        }
        return html(HttpStatus.OK, placeholder());
    }

    /// 没有前端产物时的登录表单：交给表单登录链（`POST /login`）。
    ///
    /// 表单字段用框架默认的 `username`/`password`——认证源是邮箱，提示文案写明「邮箱」。
    /// 授权流的回跳不靠这个表单：SAS 链的登录入口把原请求存进 RequestCache，
    /// 登录成功后表单登录的成功处理器按它回 `/oauth2/authorize?...`。
    private static String loginPage(HttpServletRequest request) {
        String csrf = csrfToken(request);
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>登录 · SlotSync</title>
                <style>
                body{font-family:system-ui,-apple-system,'Segoe UI',sans-serif;background:#f6f7f9;margin:0;color:#1f2328}
                main{max-width:420px;margin:64px auto;background:#fff;border:1px solid #e3e6ea;border-radius:12px;padding:32px}
                h1{font-size:20px;margin:0 0 6px}p{color:#57606a;line-height:1.7;margin:0 0 16px}
                label{display:block;font-size:13px;margin:12px 0 4px;color:#57606a}
                input{width:100%%;box-sizing:border-box;padding:9px 10px;border:1px solid #d0d7de;border-radius:8px;font-size:14px}
                button{margin-top:20px;width:100%%;padding:10px;border:0;border-radius:8px;background:#1f6feb;color:#fff;font-size:15px;cursor:pointer}
                code{background:#f0f2f5;border-radius:6px;padding:2px 6px;font-size:13px}
                </style>
                </head>
                <body>
                <main>
                <h1>登录 SlotSync</h1>
                <p>当前部署没有前端构建产物，这里是服务端直出的登录表单。</p>
                <form method="post" action="/login">
                %s
                <label for="username">邮箱</label>
                <input id="username" name="username" type="email" autocomplete="username" required autofocus>
                <label for="password">密码</label>
                <input id="password" name="password" type="password" autocomplete="current-password" required>
                <button type="submit">登录</button>
                </form>
                <p style="margin-top:16px;font-size:13px">注册接口：<code>POST /cp/v1/account/register</code>
                （<code>{"email":"…","password":"…"}</code>），注册后回到本页登录。</p>
                </main>
                </body>
                </html>
                """.formatted(csrf);
    }

    /// CSRF 令牌（掩码值，提交回去能被校验通过）；拿不到就不渲染输入框。
    private static String csrfToken(HttpServletRequest request) {
        Object attribute = request.getAttribute(CsrfToken.class.getName());
        if (!(attribute instanceof CsrfToken token)) {
            return "";
        }
        String value = token.getToken();
        if (value == null || value.isBlank()) {
            return "";
        }
        return "<input type=\"hidden\" name=\"" + HtmlUtils.htmlEscape(token.getParameterName()) + "\" value=\""
                + HtmlUtils.htmlEscape(value) + "\">";
    }

    /// 没有前端产物时的提示页：说明怎么构建前端，并给出表单登录入口。
    private static String placeholder() {
        return """
                <!DOCTYPE html>
                <html lang="zh-CN">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>SlotSync</title>
                <style>
                body{font-family:system-ui,-apple-system,'Segoe UI',sans-serif;background:#f6f7f9;margin:0;color:#1f2328}
                main{max-width:640px;margin:48px auto;background:#fff;border:1px solid #e3e6ea;border-radius:12px;padding:32px}
                h1{font-size:20px;margin:0 0 12px}p{color:#57606a;line-height:1.7}
                code{background:#f0f2f5;border-radius:6px;padding:2px 6px;font-size:13px}
                a{color:#1f6feb}
                </style>
                </head>
                <body>
                <main>
                <h1>SlotSync 控制台</h1>
                <p>当前部署没有前端构建产物：登录/注册页与授权页由后端直接提供。</p>
                <p>构建前端：<code>pnpm --filter slotsync-webui build</code>，
                然后重新构建后端（产物会打进 jar 的 <code>static/</code>）。</p>
                <p>也可以直接用表单登录：<a href="/login">/login</a></p>
                </main>
                </body>
                </html>
                """;
    }

    private static ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .body(body);
    }
}
