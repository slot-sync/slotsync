package top.bcw2.slotsync.oauth;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.springframework.web.util.HtmlUtils;

/// 授权确认页渲染（服务端直出 HTML，不引模板引擎）。
///
/// 表单提交到授权端点 `/oauth2/authorize`（与 SAS `DefaultConsentPage` 同款协议）：
/// 隐藏 `client_id`、`state`，勾选的权限点以 `scope` 参数重复提交；
/// 「拒绝」提交不带 scope（附 `cancel=1`），SAS 按 `access_denied` 回跳。
///
/// 按 cid 分组勾选：`client:{cid}:read` / `client:{cid}:write` 各一个复选框，
/// 本页让 `write` 勾选时同步只读勾选 read（提交集合仍由 SAS 与业务语义解释，
/// `write` 蕴含 `read` 由 {@link CidScopes#grants} 判定，不要求两个值同时出现在 token 里）。
public final class ConsentPageRenderer {

    private final String actionUrl;

    public ConsentPageRenderer(String actionUrl) {
        this.actionUrl = actionUrl;
    }

    public String render(String clientId, String clientName, Collection<String> requestedScopes,
            Set<String> previouslyGranted, String username, String state) {
        Map<String, Set<String>> grouped = CidScopes.groupByCid(requestedScopes);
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
                .append("label{display:flex;gap:8px;align-items:center;margin:6px 0;font-size:14px}")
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
                .append("<input type=\"hidden\" name=\"client_id\" value=\"").append(HtmlUtils.htmlEscape(clientId)).append("\">\n")
                .append("<input type=\"hidden\" name=\"state\" value=\"").append(HtmlUtils.htmlEscape(state)).append("\">\n");
        for (Map.Entry<String, Set<String>> entry : grouped.entrySet()) {
            String cid = entry.getKey();
            Set<String> requested = entry.getValue();
            boolean requestedRead = requested.contains("read");
            boolean requestedWrite = requested.contains("write");
            boolean grantedRead = previouslyGranted.contains(CidScopes.read(cid));
            boolean grantedWrite = previouslyGranted.contains(CidScopes.write(cid));
            html.append("<section class=\"cid\">\n<h2>").append(HtmlUtils.htmlEscape(cid)).append("</h2>\n");
            if (requestedRead) {
                html.append(checkbox(cid, false, true, true, grantedRead));
            } else if (grantedRead) {
                html.append(checkbox(cid, false, false, true, true));
            } else if (requestedWrite) {
                // write 蕴含 read：read 未单独请求时不提交，避免 SAS 认为提交了未请求的 scope。
                html.append(checkbox(cid, false, false, true, true));
            }
            if (requestedWrite || grantedWrite) {
                html.append(checkbox(cid, true, requestedWrite, requestedWrite, grantedWrite));
            }
            html.append("</section>\n");
        }
        html.append("<div class=\"actions\">\n")
                .append("<button class=\"primary\" type=\"submit\">允许所选权限</button>\n")
                .append("<button class=\"secondary\" type=\"submit\" name=\"cancel\" value=\"1\">拒绝</button>\n")
                .append("</div>\n</form>\n</main>\n</body>\n</html>\n");
        return html.toString();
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