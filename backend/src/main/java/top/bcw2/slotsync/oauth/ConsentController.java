package top.bcw2.slotsync.oauth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import top.bcw2.slotsync.common.ContinueTarget;
import top.bcw2.slotsync.webui.WebUiShell;

/// 授权确认页（`/oauth2/consent`）：**登录/注册页兼作 OAuth 授权页**的服务端一侧。
///
/// SAS 授权端点把用户 302 到这里（`client_id` + `scope` + `state`）。两种呈现：
/// - **浏览器导航**（Accept 含 text/html）：有前端产物时发 SPA 外壳（登录/注册页同一个应用，
///   认证后按 cid 勾选授权）；没有前端产物时回退服务端直出的确认页；
/// - **XHR**（Accept 为 application/json）：给 WebUI 用的 JSON 上下文/决策接口。
///
/// 确认动作要按 authorize 扩展参数 `policy`（base64url(JSON)）**原子创建尚不存在的 cid**：
/// 逻辑都在 {@link ConsentService}，服务端页面与 WebUI 共用同一套判定。
@Controller
public class ConsentController {

    private final ConsentService consents;

    private final ConsentPageRenderer renderer;

    private final WebUiShell shell;

    public ConsentController(ConsentService consents, WebUiShell shell) {
        this.consents = consents;
        this.renderer = new ConsentPageRenderer("/oauth2/consent");
        this.shell = shell;
    }

    /// 确认页上下文（WebUI 用）。
    ///
    /// @param policy 解码后的策略 JSON（用户可在页面上改；改完由 `scopes`/`policy` 带回）
    /// @param csrf_token 本次请求的 CSRF 令牌（掩码值），WebUI 用它提交授权表单
    public record ConsentContext(String client_id, String client_name, String username, String state,
            String redirect_uri, List<Permission> permissions, Set<String> previously_granted, String policy,
            String csrf_token, String action) {
    }

    /// 单个 cid 的可授权权限点。
    ///
    /// @param existing 该 cid 是否已登记（已登记的 cid 沿用已保存的策略，不新建）
    public record Permission(String cid, boolean read, boolean write, boolean granted_read, boolean granted_write,
            boolean existing) {
    }

    /// WebUI 提交的确认决定。
    ///
    /// @param decision `approve` 或 `deny`
    /// @param scopes 用户勾选的权限点（`client:{cid}:read|write`）
    /// @param policy 用户确认（可能已修改）后的策略 JSON
    public record ConsentDecision(String decision, String client_id, String state, List<String> scopes,
            String policy) {
    }

    /// 批准结果：把表单字段交给 WebUI，由它代浏览器 POST 回授权端点。
    ///
    /// @param created_cids 本次按策略新建的 cid
    /// @param existing_cids 沿用已保存策略（没有新建）的 cid
    public record ApproveResult(String decision, String action, String method, Map<String, Object> fields,
            List<String> created_cids, List<String> existing_cids) {
    }

    /// 拒绝结果：回跳地址。
    public record DenyResult(String decision, String redirect) {
    }

    @GetMapping("/oauth2/consent")
    public ResponseEntity<?> consent(@RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "state", required = false) String state,
            Authentication authentication, HttpServletRequest request) {
        if (prefersJson(request)) {
            return consentJson(clientId, state, authentication, request);
        }
        if (authentication == null || !authentication.isAuthenticated()) {
            return redirectToLogin(request);
        }
        String shell = this.shell.html();
        if (shell != null) {
            // 前端在位：同一套 SPA 出登录/注册与授权两个视图。
            return html(HttpStatus.OK, shell);
        }
        try {
            ConsentService.Pending pending = this.consents.pending(clientId, state, authentication.getName());
            String page = this.renderer.render(pending.clientId(), pending.clientName(), pending.permissions(),
                    pending.previouslyGranted(), pending.username(), pending.state(), pending.policy(),
                    CsrfTokens.resolve(request));
            return html(HttpStatus.OK, page);
        } catch (ConsentException ex) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage(ex.getMessage()));
        }
    }

    /// 确认页上下文（JSON）：WebUI 拿它渲染 cid 勾选与策略预填。
    private ResponseEntity<?> consentJson(String clientId, String state, Authentication authentication,
            HttpServletRequest request) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return json(HttpStatus.UNAUTHORIZED,
                    Map.of("error", "unauthorized", "message", "会话已失效，请重新登录"));
        }
        try {
            ConsentService.Pending pending = this.consents.pending(clientId, state, authentication.getName());
            List<Permission> permissions = pending.permissions().stream()
                    .map(permission -> new Permission(permission.cid(), permission.read(), permission.write(),
                            permission.grantedRead(), permission.grantedWrite(), permission.existing()))
                    .toList();
            ConsentContext context = new ConsentContext(pending.clientId(), pending.clientName(), pending.username(),
                    pending.state(), pending.redirectUri(), permissions, pending.previouslyGranted(),
                    pending.policy(), CsrfTokens.resolve(request), this.consents.authorizationEndpoint());
            return json(HttpStatus.OK, context);
        } catch (ConsentException ex) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", "invalid_request", "message", ex.getMessage()));
        }
    }

    /// 服务端直出的确认页提交（没有前端产物时的路径）。
    @PostMapping(path = "/oauth2/consent", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> submitForm(
            @RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "policy", required = false) String policy,
            @RequestParam(name = "scope", required = false) List<String> scopes,
            @RequestParam(name = "cancel", required = false) String cancel,
            Authentication authentication, HttpServletRequest request) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return redirectToLogin(request);
        }
        try {
            if (StringUtils.hasText(cancel)) {
                String redirect = this.consents.deny(clientId, state);
                return ResponseEntity.status(HttpStatus.FOUND).header("Location", redirect).build();
            }
            Set<String> approved = this.consents.approve(clientId, state, scopes, policy, authentication.getName())
                    .scopes();
            return html(HttpStatus.OK, authorizeSubmitPage(clientId, state, approved, CsrfTokens.resolve(request)));
        } catch (ConsentException ex) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage(ex.getMessage()));
        }
    }

    /// WebUI 的确认决定（JSON）。
    @PostMapping(path = "/oauth2/consent", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> submitJson(@RequestBody ConsentDecision decision, Authentication authentication,
            HttpServletRequest request) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return json(HttpStatus.UNAUTHORIZED,
                    Map.of("error", "unauthorized", "message", "会话已失效，请重新登录"));
        }
        if (!StringUtils.hasText(decision.decision())) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", "invalid_request", "message", "缺少 decision"));
        }
        try {
            if ("deny".equals(decision.decision())) {
                String redirect = this.consents.deny(decision.client_id(), decision.state());
                return json(HttpStatus.OK, new DenyResult("deny", redirect));
            }
            if (!"approve".equals(decision.decision())) {
                return json(HttpStatus.BAD_REQUEST,
                        Map.of("error", "invalid_request", "message", "未知的 decision： " + decision.decision()));
            }
            ConsentService.Approval approval = this.consents.approve(decision.client_id(), decision.state(),
                    decision.scopes(), decision.policy(), authentication.getName());
            Map<String, Object> fields = new LinkedHashMap<>();
            String csrfToken = CsrfTokens.resolve(request);
            if (StringUtils.hasText(csrfToken)) {
                fields.put(CsrfTokens.PARAMETER_NAME, csrfToken);
            }
            fields.put("client_id", decision.client_id());
            fields.put("state", decision.state());
            fields.put("scope", List.copyOf(approval.scopes()));
            ApproveResult result = new ApproveResult("approve", this.consents.authorizationEndpoint(), "POST",
                    fields, approval.createdCids(), approval.existingCids());
            return json(HttpStatus.OK, result);
        } catch (ConsentException ex) {
            return json(HttpStatus.BAD_REQUEST, Map.of("error", "invalid_request", "message", ex.getMessage()));
        }
    }

    /// 自动提交到授权端点的表单：带上同一个 CSRF 令牌，浏览器 POST 回去时才能通过校验。
    private String authorizeSubmitPage(String clientId, String state, Set<String> scopes, String csrfToken) {
        StringBuilder html = new StringBuilder(2048);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<title>正在完成授权 · SlotSync</title>\n</head>\n<body>\n")
                .append("<form id=\"consent-submit\" method=\"post\" action=\"")
                .append(org.springframework.web.util.HtmlUtils.htmlEscape(this.consents.authorizationEndpoint()))
                .append("\">\n")
                .append(ConsentPageRenderer.csrfInput(csrfToken))
                .append("<input type=\"hidden\" name=\"client_id\" value=\"")
                .append(org.springframework.web.util.HtmlUtils.htmlEscape(clientId)).append("\">\n")
                .append("<input type=\"hidden\" name=\"state\" value=\"")
                .append(org.springframework.web.util.HtmlUtils.htmlEscape(state)).append("\">\n");
        for (String scope : scopes) {
            html.append("<input type=\"hidden\" name=\"scope\" value=\"")
                    .append(org.springframework.web.util.HtmlUtils.htmlEscape(scope)).append("\">\n");
        }
        html.append("<noscript><button type=\"submit\">继续</button></noscript>\n")
                .append("</form>\n<script>document.getElementById('consent-submit').submit();</script>\n")
                .append("</body>\n</html>\n");
        return html.toString();
    }

    /// XHR 场景：Accept 明确要 JSON 才走 JSON 分支（浏览器导航一律走 HTML）。
    private static boolean prefersJson(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        if (!StringUtils.hasText(accept)) {
            return false;
        }
        return accept.contains(MediaType.APPLICATION_JSON_VALUE) && !accept.contains(MediaType.TEXT_HTML_VALUE);
    }

    /// 未登录：跳登录页，并把当前地址放进 `continue`，登录后原路回来。
    private static ResponseEntity<String> redirectToLogin(HttpServletRequest request) {
        String target = request.getRequestURI();
        String query = request.getQueryString();
        if (query != null && !query.isBlank()) {
            target = target + "?" + query;
        }
        String location = request.getContextPath() + "/login?" + ContinueTarget.PARAMETER + "="
                + URLEncoder.encode(target, StandardCharsets.UTF_8);
        return ResponseEntity.status(HttpStatus.FOUND).header("Location", location).build();
    }

    private static ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private static ResponseEntity<?> json(HttpStatus status, Object body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }
}
