package top.bcw2.slotsync.oauth;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/// `GET /oauth2/consent`：授权确认页（SAS 通过 `consentPage` 配置把用户 302 到这里）。
///
/// 只做展示：参数 `client_id`、`scope`（空格分隔）、`state` 由 SAS 拼好；本控制器
/// 校验 client 存在、scope 全部为本项目 cid 权限点后渲染分组勾选页。提交仍回
/// `/oauth2/authorize`（SAS 的 consent filter 处理），因此确认页不负责写 token。
///
/// 必须已登录（SAS 授权端点的链会要求认证）；未登录时由 SAS 入口点重定向到 `/login`。
@Controller
public class ConsentPageController {

    private final RegisteredClientRepository registeredClientRepository;

    private final OAuth2AuthorizationConsentService authorizationConsentService;

    private final ConsentPageRenderer renderer;

    public ConsentPageController(RegisteredClientRepository registeredClientRepository,
            OAuth2AuthorizationConsentService authorizationConsentService,
            AuthorizationServerSettings authorizationServerSettings) {
        this.registeredClientRepository = registeredClientRepository;
        this.authorizationConsentService = authorizationConsentService;
        this.renderer = new ConsentPageRenderer(authorizationServerSettings.getAuthorizationEndpoint());
    }

    @GetMapping("/oauth2/consent")
    public ResponseEntity<String> consentPage(@RequestParam(name = "client_id", required = false) String clientId,
            @RequestParam(name = "scope", required = false) String scope,
            @RequestParam(name = "state", required = false) String state,
            Authentication authentication, HttpServletRequest request) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            return html(400, ConsentPageRenderer.errorPage("缺少 client_id 或 state 参数"));
        }
        if (authentication == null || !authentication.isAuthenticated()) {
            // 未登录不应走到这里（SAS 链已重定向登录）；保险起见回登录页。
            return ResponseEntity.status(302).header("Location", request.getContextPath() + "/login").build();
        }
        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);
        if (registeredClient == null) {
            return html(400, ConsentPageRenderer.errorPage("客户端未登记：" + clientId));
        }
        Set<String> requested = parseScopes(scope);
        if (requested.isEmpty()) {
            return html(400, ConsentPageRenderer.errorPage("请求中没有可授权的客户端权限"));
        }
        OAuth2AuthorizationConsent previous =
                this.authorizationConsentService.findById(registeredClient.getId(), authentication.getName());
        Set<String> previouslyGranted =
                previous == null ? Set.of() : new LinkedHashSet<>(previous.getScopes());
        String clientName = StringUtils.hasText(registeredClient.getClientName())
                ? registeredClient.getClientName() : registeredClient.getClientId();
        String page = this.renderer.render(registeredClient.getClientId(), clientName, requested, previouslyGranted,
                authentication.getName(), state);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .cacheControl(CacheControl.noStore())
                .body(page);
    }

    private static Set<String> parseScopes(String scope) {
        Set<String> requested = new LinkedHashSet<>();
        if (scope == null) {
            return requested;
        }
        for (String candidate : scope.trim().split("\\s+")) {
            if (CidScopes.isValid(candidate)) {
                requested.add(candidate);
            }
        }
        return requested;
    }

    private static ResponseEntity<String> html(int status, String body) {
        return ResponseEntity.status(status)
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .cacheControl(CacheControl.noStore())
                .body(body);
    }
}