package top.bcw2.slotsync.oauth;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.web.util.UrlUtils;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.savedrequest.SavedRequest;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

import top.bcw2.slotsync.cp.client.ClientService;

/// 授权确认页（SAS 通过 `consentPage` 配置把用户 302 到 `GET /oauth2/consent`）。
///
/// 确认页由本项目接管（不是 SAS 的 `DefaultConsentPage`），因为同意动作还要
/// 按 authorize 扩展参数 `policy`（base64url(JSON)）**原子创建尚不存在的 cid**：
/// - `GET`：按 `state` 取回 SAS 暂存的授权请求，渲染 cid 勾选 + 策略预填；
/// - `POST`：校验勾选 ⊆ 请求的 scope，用页面策略创建新 cid（已存在忽略），
///   然后返回自动提交到 `/oauth2/authorize` 的表单，让 SAS 正常走 consent 流程；
/// - 「拒绝」不回 SAS（否则会留下一条未完成的授权记录）：删掉暂存授权后直接 302 回
///   `redirect_uri?error=access_denied&state=...`。
///
/// 必须已登录（SAS 授权端点的链会要求认证）；未登录时由入口点重定向到 `/login`。
@Controller
public class ConsentPageController {

    /// authorize 扩展参数名（SDK/WebUI 传 base64url 编码的完整策略 JSON）。
    static final String POLICY_PARAMETER = "policy";

    private static final String OPENID_SCOPE = "openid";

    private final RegisteredClientRepository registeredClientRepository;

    private final OAuth2AuthorizationConsentService authorizationConsentService;

    private final OAuth2AuthorizationService authorizationService;

    private final ClientService clients;

    private final String authorizationEndpoint;

    public ConsentPageController(RegisteredClientRepository registeredClientRepository,
            OAuth2AuthorizationConsentService authorizationConsentService,
            OAuth2AuthorizationService authorizationService, ClientService clients,
            AuthorizationServerSettings authorizationServerSettings) {
        this.registeredClientRepository = registeredClientRepository;
        this.authorizationConsentService = authorizationConsentService;
        this.authorizationService = authorizationService;
        this.clients = clients;
        this.authorizationEndpoint = authorizationServerSettings.getAuthorizationEndpoint();
    }

    @GetMapping("/oauth2/consent")
    public ResponseEntity<?> consentPage(@RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "state", required = false) String state,
            Authentication authentication, HttpServletRequest request) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage("缺少 client_id 或 state 参数"));
        }
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return redirectToLogin(request);
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Location", UriComponentsBuilder.fromPath("/")
                        .queryParam("oauth", "consent")
                        .queryParam("client_id", clientId)
                        .queryParam("state", state)
                        .build().encode().toUriString())
                .cacheControl(CacheControl.noStore())
                .build();
    }

    /// Supplies only the current authenticated user's pending request to the WebUI consent screen.
    @GetMapping("/oauth2/consent/data")
    public ResponseEntity<?> consentData(@RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "state", required = false) String state,
            Authentication authentication, HttpServletRequest request) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "unauthorized", "message", "请先登录后再授权"));
        }
        try {
            ConsentData data = findConsentData(clientId, state, authentication, request);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                    .body(Map.of("error", "invalid_request", "message", ex.getMessage()));
        }
    }

    /// Completes the login initiated by the OAuth authorize endpoint, returning to its saved request.
    @GetMapping("/oauth2/resume")
    public ResponseEntity<Void> resumeOAuth(Authentication authentication, HttpServletRequest request,
            jakarta.servlet.http.HttpServletResponse response) {
        HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return ResponseEntity.status(HttpStatus.FOUND).header("Location", "/?oauth=login").build();
        }
        SavedRequest saved = requestCache.getRequest(request, response);
        if (saved == null || !StringUtils.hasText(saved.getRedirectUrl())) {
            return ResponseEntity.status(HttpStatus.FOUND).header("Location", "/").build();
        }
        URI savedUri;
        try {
            savedUri = URI.create(saved.getRedirectUrl());
        } catch (IllegalArgumentException ex) {
            requestCache.removeRequest(request, response);
            return ResponseEntity.status(HttpStatus.FOUND).header("Location", "/").build();
        }
        String location = savedUri.getRawPath();
        if (!this.authorizationEndpoint.equals(location)) {
            requestCache.removeRequest(request, response);
            return ResponseEntity.status(HttpStatus.FOUND).header("Location", "/").build();
        }
        if (StringUtils.hasText(savedUri.getRawQuery())) {
            location += "?" + savedUri.getRawQuery();
        }
        requestCache.removeRequest(request, response);
        return ResponseEntity.status(HttpStatus.FOUND).header("Location", location).build();
    }

    private ConsentData findConsentData(String clientId, String state, Authentication authentication,
            HttpServletRequest request) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            throw new IllegalArgumentException("缺少 client_id 或 state 参数");
        }
        OAuth2AuthorizationRequest authorizationRequest = requestOf(pendingAuthorization(state));
        if (authorizationRequest == null) {
            throw new IllegalArgumentException("授权请求已失效，请回到应用重新发起登录");
        }
        if (!clientId.equals(authorizationRequest.getClientId())) {
            throw new IllegalArgumentException("client_id 与授权请求不一致");
        }
        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);
        if (registeredClient == null) {
            throw new IllegalArgumentException("客户端未登记：" + clientId);
        }
        Set<String> requested = cidScopes(authorizationRequest.getScopes());
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("请求中没有可授权的客户端权限");
        }
        OAuth2AuthorizationConsent previous =
                this.authorizationConsentService.findById(registeredClient.getId(), authentication.getName());
        Set<String> previouslyGranted = previous == null ? Set.of() : new LinkedHashSet<>(previous.getScopes());
        Set<String> existingCids = new LinkedHashSet<>();
        for (String cid : CidScopes.cids(requested)) {
            if (this.clients.exists(authentication.getName(), cid)) {
                existingCids.add(cid);
            }
        }
        String clientName = StringUtils.hasText(registeredClient.getClientName())
                ? registeredClient.getClientName() : registeredClient.getClientId();
        return new ConsentData(registeredClient.getClientId(), clientName, authentication.getName(), state,
                requested, previouslyGranted, existingCids, decodePolicy(authorizationRequest),
                CsrfTokens.resolve(request));
    }

    public record ConsentData(String clientId, String clientName, String username, String state,
            Set<String> requestedScopes, Set<String> previouslyGrantedScopes, Set<String> existingCids,
            String policy, String csrfToken) { }

    /// 用户提交确认页：先落 cid（新 cid 用页面上的策略），再代浏览器提交 SAS。
    @PostMapping("/oauth2/consent")
    public ResponseEntity<String> submit(@RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "policy", required = false) String policy,
            @RequestParam(name = "scope", required = false) List<String> scopes,
            @RequestParam(name = "cancel", required = false) String cancel,
            Authentication authentication, HttpServletRequest request) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage("缺少 client_id 或 state 参数"));
        }
        if (authentication == null || !authentication.isAuthenticated()) {
            return redirectToLogin(request);
        }
        OAuth2Authorization authorization = pendingAuthorization(state);
        OAuth2AuthorizationRequest authorizationRequest = requestOf(authorization);
        if (authorizationRequest == null) {
            return html(HttpStatus.BAD_REQUEST,
                    ConsentPageRenderer.errorPage("授权请求已失效，请回到应用重新发起登录"));
        }
        if (!clientId.equals(authorizationRequest.getClientId())) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage("client_id 与授权请求不一致"));
        }
        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);
        if (registeredClient == null
                || !registeredClient.getRedirectUris().contains(authorizationRequest.getRedirectUri())
                || !UrlUtils.isValidRedirectUrl(authorizationRequest.getRedirectUri())) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage("回调地址无效"));
        }
        if (StringUtils.hasText(cancel)) {
            return deny(authorization, authorizationRequest);
        }
        Set<String> requested = authorizationRequest.getScopes();
        Set<String> approved = new LinkedHashSet<>();
        if (scopes != null) {
            for (String scope : scopes) {
                if (CidScopes.isValid(scope) && requested.contains(scope)) {
                    approved.add(scope);
                }
            }
        }
        // OIDC：确认页只列 cid 权限点；用户允许 cid 权限时把请求里的 openid 一并提交，
        // id_token 才会签发（SAS 允许纯 openid 的授权，但那样不会走到确认页）。
        if (requested.contains(OPENID_SCOPE)) {
            approved.add(OPENID_SCOPE);
        }
        if (approved.isEmpty()) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage("至少选择一项要授予的权限"));
        }
        String failure = ensureClients(authentication.getName(), approved, policy);
        if (failure != null) {
            return html(HttpStatus.BAD_REQUEST, ConsentPageRenderer.errorPage(failure));
        }
        return html(HttpStatus.OK, authorizeSubmitPage(clientId, state, approved, CsrfTokens.resolve(request)));
    }

    /// 为勾选里尚不存在的 cid 用策略创建；返回错误信息，成功返回 null。
    private String ensureClients(String userId, Set<String> approved, String policy) {
        Set<String> missing = new LinkedHashSet<>();
        for (String cid : CidScopes.groupByCid(approved).keySet()) {
            if (!this.clients.exists(userId, cid)) {
                missing.add(cid);
            }
        }
        if (missing.isEmpty()) {
            return null;
        }
        if (!StringUtils.hasText(policy)) {
            return "新建 cid 需要提供完整的策略 JSON";
        }
        for (String cid : missing) {
            try {
                this.clients.create(userId, cid, policy);
            } catch (top.bcw2.slotsync.cp.ApiException ex) {
                // 并发下已被同一次确认创建：视为成功。
                if (ex.status() != HttpStatus.CONFLICT) {
                    return ex.getMessage();
                }
            }
        }
        return null;
    }

    private ResponseEntity<String> deny(OAuth2Authorization authorization,
            OAuth2AuthorizationRequest authorizationRequest) {
        this.authorizationService.remove(authorization);
        UriComponentsBuilder location = UriComponentsBuilder.fromUriString(authorizationRequest.getRedirectUri())
                .queryParam("error", "access_denied");
        if (StringUtils.hasText(authorizationRequest.getState())) {
            location.queryParam("state", authorizationRequest.getState());
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Location", location.build().encode().toUriString())
                .build();
    }

    /// 自动提交到授权端点的表单：带上同一个 CSRF 令牌，浏览器 POST 回去时才能通过校验。
    private String authorizeSubmitPage(String clientId, String state, Set<String> scopes, String csrfToken) {
        StringBuilder html = new StringBuilder(2048);
        html.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"utf-8\">\n")
                .append("<title>正在完成授权 · SlotSync</title>\n</head>\n<body>\n")
                .append("<form id=\"consent-submit\" method=\"post\" action=\"")
                .append(HtmlUtils.htmlEscape(this.authorizationEndpoint)).append("\">\n")
                .append(ConsentPageRenderer.csrfInput(csrfToken))
                .append("<input type=\"hidden\" name=\"client_id\" value=\"")
                .append(HtmlUtils.htmlEscape(clientId)).append("\">\n")
                .append("<input type=\"hidden\" name=\"state\" value=\"")
                .append(HtmlUtils.htmlEscape(state)).append("\">\n");
        for (String scope : scopes) {
            html.append("<input type=\"hidden\" name=\"scope\" value=\"")
                    .append(HtmlUtils.htmlEscape(scope)).append("\">\n");
        }
        html.append("<noscript><button type=\"submit\">继续</button></noscript>\n")
                .append("</form>\n<script>document.getElementById('consent-submit').submit();</script>\n")
                .append("</body>\n</html>\n");
        return html.toString();
    }

    /// 按 state 从 SAS 授权存储取回待确认的授权（state 只作为一次性键使用）。
    private OAuth2Authorization pendingAuthorization(String state) {
        return this.authorizationService.findByToken(state, new OAuth2TokenType(OAuth2ParameterNames.STATE));
    }

    private static OAuth2AuthorizationRequest requestOf(OAuth2Authorization authorization) {
        if (authorization == null) {
            return null;
        }
        Object attribute = authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
        return attribute instanceof OAuth2AuthorizationRequest request ? request : null;
    }

    private static Set<String> cidScopes(Set<String> scopes) {
        Set<String> cidScopes = new LinkedHashSet<>();
        for (String scope : scopes) {
            if (CidScopes.isValid(scope)) {
                cidScopes.add(scope);
            }
        }
        return cidScopes;
    }

    /// 解码 authorize 扩展参数 `policy`；缺失/非法 base64 时返回 null（页面留空，提交时再校验）。
    static String decodePolicy(OAuth2AuthorizationRequest authorizationRequest) {
        Object raw = authorizationRequest.getAdditionalParameters().get(POLICY_PARAMETER);
        if (!(raw instanceof String encoded) || encoded.isBlank()) {
            return null;
        }
        try {
            return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static ResponseEntity<String> redirectToLogin(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Location", request.getContextPath() + "/?oauth=login")
                .build();
    }

    private static ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .body(body);
    }
}
