package top.bcw2.slotsync.oauth;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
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
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.client.ClientService;

/// 授权确认的业务逻辑：服务端确认页与 WebUI 授权页（登录/注册页兼作）共用。
///
/// 确认动作要按 authorize 扩展参数 `policy`（base64url(JSON)）**原子创建尚不存在的 cid**：
/// - {@link #pending}：按 `state` 取回 SAS 暂存的授权请求，整理出 cid 权限点与策略预填内容；
/// - {@link #approve}：校验勾选 ⊆ 请求 scope（多勾选直接报错），用页面策略创建缺失 cid；
/// - {@link #deny}：删掉暂存授权后回 `redirect_uri?error=access_denied&state=...`。
///
/// 页面上的策略只对**新建**的 cid 生效：已登记的 cid 沿用它自己已保存的策略
/// （授权页改策略会波及别的使用者，改策略请走 `PUT /cp/v1/clients/{cid}/policy`），
/// 哪些 cid 新建、哪些沿用由 {@link Approval} 如实带回给页面。
///
/// 三步都不直接碰 SAS 的授权端点：批准后由调用方把 scope 集合交回
/// `/oauth2/authorize`（服务端页面自动提交表单，WebUI 用 JSON 拿到同样的表单字段）。
@Service
public class ConsentService {

    /// authorize 扩展参数名（SDK/WebUI 传 base64url 编码的完整策略 JSON）。
    static final String POLICY_PARAMETER = "policy";

    private static final String OPENID_SCOPE = "openid";

    private final RegisteredClientRepository registeredClientRepository;

    private final OAuth2AuthorizationConsentService authorizationConsentService;

    private final OAuth2AuthorizationService authorizationService;

    private final ClientService clients;

    private final String authorizationEndpoint;

    public ConsentService(RegisteredClientRepository registeredClientRepository,
            OAuth2AuthorizationConsentService authorizationConsentService,
            OAuth2AuthorizationService authorizationService, ClientService clients,
            AuthorizationServerSettings authorizationServerSettings) {
        this.registeredClientRepository = registeredClientRepository;
        this.authorizationConsentService = authorizationConsentService;
        this.authorizationService = authorizationService;
        this.clients = clients;
        this.authorizationEndpoint = authorizationServerSettings.getAuthorizationEndpoint();
    }

    /// SAS 授权端点地址（确认通过后要把 scope 集合交回这里）。
    public String authorizationEndpoint() {
        return this.authorizationEndpoint;
    }

    /// 待确认的授权上下文：确认页（HTML/JSON）据此渲染。
    ///
    /// @param permissions 请求里出现的 cid 权限点（含历史已授权标记）
    /// @param previouslyGranted 该 client 对该用户历史已授权的 scope
    /// @param policy 解码后的策略 JSON（可能为 null：请求没带或带了非法 base64）
    public record Pending(String clientId, String clientName, String username, String state,
            List<CidPermission> permissions, Set<String> previouslyGranted, String policy,
            String redirectUri) {
    }

    /// 单个 cid 的可授权权限点。
    ///
    /// @param read 请求里是否出现 `client:{cid}:read`
    /// @param write 请求里是否出现 `client:{cid}:write`
    /// @param grantedRead 历史是否已授予读权限
    /// @param grantedWrite 历史是否已授予写权限
    /// @param existing 该 cid 是否已在用户自己的客户端登记里（已登记的 cid 沿用已保存的策略）
    public record CidPermission(String cid, boolean read, boolean write, boolean grantedRead,
            boolean grantedWrite, boolean existing) {
    }

    /// 批准结果。
    ///
    /// @param scopes 要交回 SAS 授权端点的 scope 集合（含 OIDC 的 `openid`）
    /// @param createdCids 本次按页面策略**新建**的 cid
    /// @param existingCids 沿用已保存策略（没有新建）的 cid
    public record Approval(Set<String> scopes, List<String> createdCids, List<String> existingCids) {
    }

    /// 新建/沿用策略的 cid 划分（内部用）。
    private record CidOutcome(List<String> created, List<String> existing) {
    }

    /// 取出待确认的授权上下文；参数或授权请求不合法时抛 {@link ConsentException}。
    public Pending pending(String clientId, String state, String username) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            throw new ConsentException("缺少 client_id 或 state 参数");
        }
        OAuth2AuthorizationRequest authorizationRequest = requestOf(pendingAuthorization(state));
        if (authorizationRequest == null) {
            throw new ConsentException("授权请求已失效，请回到应用重新发起登录");
        }
        if (!clientId.equals(authorizationRequest.getClientId())) {
            throw new ConsentException("client_id 与授权请求不一致");
        }
        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);
        if (registeredClient == null) {
            throw new ConsentException("客户端未登记：" + clientId);
        }
        Set<String> requested = cidScopes(authorizationRequest.getScopes());
        if (requested.isEmpty()) {
            throw new ConsentException("请求中没有可授权的客户端权限");
        }
        OAuth2AuthorizationConsent previous =
                this.authorizationConsentService.findById(registeredClient.getId(), username);
        Set<String> previouslyGranted =
                previous == null ? Set.of() : new LinkedHashSet<>(previous.getScopes());
        String clientName = StringUtils.hasText(registeredClient.getClientName())
                ? registeredClient.getClientName() : registeredClient.getClientId();
        List<CidPermission> permissions = permissions(requested, previouslyGranted, existingCids(username, requested));
        return new Pending(registeredClient.getClientId(), clientName, username, state, permissions,
                previouslyGranted, decodePolicy(authorizationRequest), authorizationRequest.getRedirectUri());
    }

    /// 用户批准：校验勾选 ⊆ 请求 scope，按需用策略原子创建缺失 cid。
    ///
    /// 勾选里出现**请求中没有**的 scope 一律报错（不静默丢弃）：确认页只授予
    /// 请求方要过的 cid 权限点，多授予等于越权。
    ///
    /// @param scopes 用户勾选的权限点
    /// @param policy 用户确认后的策略 JSON（只对**新建** cid 生效；已登记的 cid 沿用已保存的策略）
    /// @return 批准结果：交回 SAS 的 scope 集合 + 新建/沿用策略的 cid
    public Approval approve(String clientId, String state, Collection<String> scopes, String policy,
            String username) {
        if (!StringUtils.hasText(clientId) || !StringUtils.hasText(state)) {
            throw new ConsentException("缺少 client_id 或 state 参数");
        }
        OAuth2AuthorizationRequest authorizationRequest = requestOf(pendingAuthorization(state));
        if (authorizationRequest == null) {
            throw new ConsentException("授权请求已失效，请回到应用重新发起登录");
        }
        if (!clientId.equals(authorizationRequest.getClientId())) {
            throw new ConsentException("client_id 与授权请求不一致");
        }
        RegisteredClient registeredClient = this.registeredClientRepository.findByClientId(clientId);
        if (registeredClient == null
                || !registeredClient.getRedirectUris().contains(authorizationRequest.getRedirectUri())
                || !isValidRedirectUrl(authorizationRequest.getRedirectUri())) {
            throw new ConsentException("回调地址无效");
        }
        Set<String> requested = authorizationRequest.getScopes();
        Set<String> approved = new LinkedHashSet<>();
        if (scopes != null) {
            for (String scope : scopes) {
                if (!requested.contains(scope)) {
                    throw new ConsentException("请求了未授权的权限：" + scope);
                }
                if (!CidScopes.isValid(scope)) {
                    throw new ConsentException("确认页只授予 cid 权限点：" + scope);
                }
                approved.add(scope);
            }
        }
        // OIDC：确认页只列 cid 权限点；用户允许 cid 权限时把请求里的 openid 一并提交，
        // id_token 才会签发（SAS 允许纯 openid 的授权，但那样不会走到确认页）。
        if (requested.contains(OPENID_SCOPE)) {
            approved.add(OPENID_SCOPE);
        }
        if (approved.isEmpty()) {
            throw new ConsentException("至少选择一项要授予的权限");
        }
        CidOutcome outcome = ensureClients(username, approved, policy);
        return new Approval(approved, outcome.created(), outcome.existing());
    }

    /// 用户拒绝：删掉暂存授权后回 client 的 `error=access_denied`。
    ///
    /// @return 回跳地址（相对或绝对，由 redirect_uri 决定）
    public String deny(String clientId, String state) {
        OAuth2Authorization authorization = pendingAuthorization(state);
        OAuth2AuthorizationRequest authorizationRequest = requestOf(authorization);
        if (authorizationRequest == null) {
            throw new ConsentException("授权请求已失效，请回到应用重新发起登录");
        }
        if (!clientId.equals(authorizationRequest.getClientId())) {
            throw new ConsentException("client_id 与授权请求不一致");
        }
        this.authorizationService.remove(authorization);
        UriComponentsBuilder location = UriComponentsBuilder
                .fromUriString(authorizationRequest.getRedirectUri())
                .queryParam("error", "access_denied");
        if (StringUtils.hasText(authorizationRequest.getState())) {
            location.queryParam("state", authorizationRequest.getState());
        }
        return location.build().encode().toUriString();
    }

    /// 为勾选里尚不存在的 cid 用策略创建（幂等：已存在视为成功）。
    ///
    /// 已登记的 cid **不动它的策略**：策略是这个 cid 对所有数据使用者的留存约定，
    /// 在授权页改它会波及别的使用者；要改请走 `PUT /cp/v1/clients/{cid}/policy`。
    /// 返回值把两种 cid 分开，页面与 WebUI 都要如实告知用户。
    private CidOutcome ensureClients(String userId, Set<String> approved, String policy) {
        List<String> created = new ArrayList<>();
        List<String> existing = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String cid : CidScopes.groupByCid(approved).keySet()) {
            if (this.clients.exists(userId, cid)) {
                existing.add(cid);
            } else {
                missing.add(cid);
            }
        }
        if (!missing.isEmpty() && !StringUtils.hasText(policy)) {
            throw new ConsentException("新建 cid 需要提供完整的策略 JSON");
        }
        for (String cid : missing) {
            try {
                this.clients.create(userId, cid, policy);
                created.add(cid);
            } catch (ApiException ex) {
                // 并发下已被同一次确认创建：视为成功（该 cid 已有自己的策略）。
                if (ex.status() != HttpStatus.CONFLICT) {
                    throw new ConsentException(ex.getMessage());
                }
                existing.add(cid);
            }
        }
        return new CidOutcome(List.copyOf(created), List.copyOf(existing));
    }

    /// 请求里出现、且用户已经登记过的 cid（这些 cid 沿用已保存的策略，不新建）。
    private Set<String> existingCids(String userId, Set<String> requested) {
        Set<String> existing = new LinkedHashSet<>();
        for (String cid : CidScopes.groupByCid(requested).keySet()) {
            if (this.clients.exists(userId, cid)) {
                existing.add(cid);
            }
        }
        return existing;
    }

    /// 把请求里的 scope 整理成按 cid 排序的权限点列表（页面顺序稳定）。
    private static List<CidPermission> permissions(Set<String> requested, Set<String> previouslyGranted,
            Set<String> existingCids) {
        Map<String, Set<String>> grouped = CidScopes.groupByCid(requested);
        return grouped.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> {
                    String cid = entry.getKey();
                    Set<String> modes = entry.getValue();
                    return new CidPermission(cid, modes.contains("read"), modes.contains("write"),
                            previouslyGranted.contains(CidScopes.read(cid)),
                            previouslyGranted.contains(CidScopes.write(cid)),
                            existingCids.contains(cid));
                })
                .toList();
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
        if (scopes != null) {
            for (String scope : scopes) {
                if (CidScopes.isValid(scope)) {
                    cidScopes.add(scope);
                }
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

    /// 回调地址必须是 http/https（绝对地址以登记为准，相对地址放行）；
    /// 再挡一层 `javascript:` 之类的危险协议。
    private static boolean isValidRedirectUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return false;
        }
        try {
            String scheme = URI.create(url).getScheme();
            return scheme == null || scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https");
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
