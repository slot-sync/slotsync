package top.bcw2.slotsync.oauth;

import java.util.List;
import java.util.Set;

import org.springframework.web.util.HtmlUtils;

/// 授权确认页渲染（服务端直出 HTML，不引模板引擎）。
///
/// 表单提交到本项目自己的 `POST /oauth2/consent`：由 {@link ConsentController}
/// 校验用户勾选的 cid、按需用页面上的策略 JSON 原子创建新 cid，再代浏览器
/// POST 到 SAS `/oauth2/authorize` 完成确认。策略 JSON 是 authorize 扩展参数
/// `policy`（base64url）解码后的原文，WebUI/SDK 预填；用户可修改。
///
/// 按 cid 分组勾选：`client:{cid}:read` / `client:{cid}:write` 各一个复选框，
/// `write` 勾选时同步只读勾选 read（提交集合仍由 SAS 与业务语义解释，
/// `write` 蕴含 `read` 由 {@link CidScopes#grants} 判定，不要求两个值同时出现在 token 里）。
///
/// 这是 WebUI 不可用时的回退页面；WebUI 已构建时由前端渲染同一份语义。
public final class ConsentPageRenderer {

    private final String actionUrl;

    public ConsentPageRenderer(String actionUrl) {
        this.actionUrl = actionUrl;
    }

    /// @param permissions 请求里出现的 cid 权限点（含历史已授权标记与是否已登记）
    /// @param csrfToken 回填到表单的 CSRF 令牌（null 表示本次渲染没有令牌，提交会被拒）
    public String render(String clientId, String clientName, List<ConsentService.CidPermission> permissions,
            Set<String> previouslyGranted, String username, String state, String policyJson, String csrfToken) {
        String policy = policyJson == null ? "" : policyJson;
        List<String> newCids = permissions.stream().filter(permission -> !permission.existing())
                .map(ConsentService.CidPermission::cid).toList();
        List<String> existingCids = permissions.stream().filter(ConsentService.CidPermission::existing)
                .map(ConsentService.CidPermission::cid).toList();
        StringBuilder html = new StringBuilder(4096);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>授权确认 · SlotSync</title>\n")
                .append("<style>")
                .append("body{font-family:system-ui,-apple-system,'Segoe UI',sans-serif;background:#f6f7f9;margin:0;color:#1f2328}")
                .append("main{max-width:640px;margin:48px auto;background:#fff;border:1px solid #e3e6ea;border-radius:12px;padding:32px}")
                .append("h1{font-size:20px;margin:0 0 8px}p.lead{margin:0 0 24px;color:#57606a;line-height:1.6}")
                .append(".cid{border:1px solid #e3e6ea;border-radius:8px;padding:12px 16px;margin-bottom:12px}")
                .append(".cid h2{font-size:14px;margin:0 0 8px;font-family:ui-monospace,monospace}")
                .append(".cid h2 .tag{font-family:system-ui,sans-serif;font-size:12px;color:#57606a;margin-left:8px}")
                .append(".hint{font-size:13px;color:#57606a;line-height:1.6}")
                .append("label{display:flex;gap:8px;align-items:center;margin:6px 0;font-size:14px}")
                .append("label.policy{display:block;margin-top:24px}")
                .append("label.policy span{display:block;margin-bottom:8px;color:#57606a}")
                .append("textarea{width:100%;box-sizing:border-box;font-family:ui-monospace,monospace;font-size:13px;")
                .append("border:1px solid #d0d7de;border-radius:8px;padding:10px;resize:vertical}")
                .append(".actions{display:flex;gap:12px;margin-top:24px}")
                .append("button{font-size:14px;padding:10px 20px;border-radius:8px;border:1px solid transparent;cursor:pointer}")
                .append("button.primary{background:#1f6feb;color:#fff}button.secondary{background:#fff;border-color:#d0d7de;color:#1f2328}")
                .append("</style>\n</head>\n<body>\n<main>\n")
                .append("<h1>授权确认</h1>\n<p class=\"lead\">应用 <strong>")
                .append(HtmlUtils.htmlEscape(clientName))
                .append("</strong> 请求访问 <strong>")
                .append(HtmlUtils.htmlEscape(username))
                .append("</strong> 的以下客户端数据。数据权限按客户端（cid）授予，勾选后该 cid 下所有 slot 自动生效，后续新建的 slot 同样被覆盖。</p>\n")
                .append("<form method=\"post\" action=\"").append(HtmlUtils.htmlEscape(this.actionUrl)).append("\">\n")
                .append(csrfInput(csrfToken))
                .append("<input type=\"hidden\" name=\"client_id\" value=\"").append(HtmlUtils.htmlEscape(clientId)).append("\">\n")
                .append("<input type=\"hidden\" name=\"state\" value=\"").append(HtmlUtils.htmlEscape(state)).append("\">\n");
        for (ConsentService.CidPermission permission : permissions) {
            String cid = permission.cid();
            html.append("<section class=\"cid\">\n<h2>").append(HtmlUtils.htmlEscape(cid));
            if (permission.existing()) {
                html.append("<span class=\"tag\">已登记 · 沿用已保存的策略</span>");
            }
            html.append("</h2>\n");
            if (permission.read()) {
                html.append(checkbox(cid, false, true, true, false));
            } else if (permission.grantedRead()) {
                html.append(checkbox(cid, false, false, true, true));
            } else if (permission.write()) {
                // write 蕴含 read：read 未单独请求时不提交，避免 SAS 认为提交了未请求的 scope。
                html.append(checkbox(cid, false, false, true, true));
            }
            if (permission.write() || permission.grantedWrite()) {
                html.append(checkbox(cid, true, permission.write(), permission.write(), permission.grantedWrite()));
            }
            html.append("</section>\n");
        }
        html.append("<label class=\"policy\" for=\"policy\"><span>数据策略 JSON（用于新建 cid，可在提交前修改）</span>")
                .append("<textarea id=\"policy\" name=\"policy\" rows=\"12\" spellcheck=\"false\"")
                .append(" placeholder=\"{}  // 完整策略 JSON，例如 {&quot;v&quot;:1,...}\">")
                .append(HtmlUtils.htmlEscape(policy))
                .append("</textarea></label>\n")
                .append("<p class=\"hint\">")
                .append(HtmlUtils.htmlEscape(policyHint(newCids, existingCids)))
                .append("</p>\n")
                .append("<div class=\"actions\">\n")
                .append("<button class=\"primary\" type=\"submit\">允许所选权限</button>\n")
                .append("<button class=\"secondary\" type=\"submit\" name=\"cancel\" value=\"1\">拒绝</button>\n")
                .append("</div>\n</form>\n</main>\n</body>\n</html>\n");
        return html.toString();
    }

    /// 策略提示：说清楚这份策略会落到哪些 cid 上，哪些 cid 沿用已保存的策略。
    private static String policyHint(List<String> newCids, List<String> existingCids) {
        if (newCids.isEmpty()) {
            return "本次授权不新建 cid，沿用各 cid 已保存的策略（如需修改请到账户设置里改策略）。";
        }
        StringBuilder hint = new StringBuilder("本次将新建 cid：").append(String.join("、", newCids))
                .append("，按上面的策略创建。");
        if (!existingCids.isEmpty()) {
            hint.append("已登记的 cid：").append(String.join("、", existingCids))
                    .append(" 沿用已保存的策略（如需修改请到账户设置里改策略）。");
        }
        return hint.toString();
    }

    /// CSRF 隐藏域：令牌为空时不渲染（提交会被 Spring Security 拒绝，fail closed）。
    static String csrfInput(String csrfToken) {
        if (csrfToken == null || csrfToken.isBlank()) {
            return "";
        }
        return "<input type=\"hidden\" name=\"" + CsrfTokens.PARAMETER_NAME + "\" value=\""
                + HtmlUtils.htmlEscape(csrfToken) + "\">\n";
    }

    /// {@code submitted=false} 的复选框不带 {@code name}，仅作「已授予/随 write 隐含」展示：
    /// SAS 的 consent provider 拒绝提交「未在 authorize 请求中出现」的 scope（invalid_scope）。
    private static String checkbox(String cid, boolean write, boolean submitted, boolean checked, boolean disabled) {
        String scope = write ? CidScopes.write(cid) : CidScopes.read(cid);
        StringBuilder html = new StringBuilder();
        html.append("<label><input type=\"checkbox\"");
        if (submitted) {
            html.append(" name=\"scope\"");
        }
        html.append(" value=\"").append(HtmlUtils.htmlEscape(scope)).append('"');
        if (checked) {
            html.append(" checked");
        }
        if (disabled) {
            html.append(" disabled");
        }
        html.append("> ").append(write ? "写入（write，含读取）" : "读取（read）").append("</label>\n");
        return html.toString();
    }

    /// 无可用 scope 的 400 页（authorize 端点的 client/redirect_uri 校验由 SAS 直接 400）。
    public static String errorPage(String message) {
        return "<!DOCTYPE html>\n<html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>请求无效 · SlotSync</title></head>"
                + "<body style=\"font-family:system-ui,sans-serif;max-width:640px;margin:48px auto\">"
                + "<h1 style=\"font-size:20px\">请求无效</h1><p>" + HtmlUtils.htmlEscape(message) + "</p></body></html>";
    }
}
