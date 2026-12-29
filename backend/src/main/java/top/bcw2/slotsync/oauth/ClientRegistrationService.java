package top.bcw2.slotsync.oauth;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/// RFC 7591 动态客户端注册的校验与落库（issue #32）。
///
/// 三条硬约束都来自本项目自己的模型，不是协议默认值：
/// - **public client**：`token_endpoint_auth_method` 只接受 `none`。本项目的授权都是
///   用户在场确认（PKCE + 确认页），client 没有 secret，发了也没处存、没处验。
/// - **redirect_uri**：必须 https（loopback 例外）。注册端点匿名可访问，放出去的
///   redirect_uri 有可能会被拿去做钓鱼跳转，只允许 https 能挡掉一部分低级玩法。
/// - **scope 是模板**：`client:{cid}:read|write`，cid 段可 `*`。注册时并不知道用户会
///   授权哪些 cid，所以这里登记的是"允许申请的形状"，具体权限点在授权时按模板校验
///   （见 {@link ScopeTemplate}、{@link CidScopeValidator}）。不传 scope 的 client
///   没有任何模板，授权时一个 cid 权限点都申请不到，只能拿到 openid。
@Service
public class ClientRegistrationService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Set<String> ALLOWED_GRANT_TYPES = Set.of(
            AuthorizationGrantType.AUTHORIZATION_CODE.getValue(),
            AuthorizationGrantType.REFRESH_TOKEN.getValue(), DeviceGrant.GRANT_TYPE_VALUE);

    private static final String AUTHORIZATION_CODE = AuthorizationGrantType.AUTHORIZATION_CODE.getValue();

    private static final String RESPONSE_TYPE_CODE = "code";

    private static final int MAX_REDIRECT_URIS = 10;

    private static final int MAX_REDIRECT_URI_LENGTH = 512;

    private static final int MAX_CLIENT_NAME_LENGTH = 200;

    private static final int MAX_CLIENT_ID_BYTES = 32;

    private static final int MAX_CLIENT_ID_ATTEMPTS = 5;

    private final DynamicClientRepository clients;

    private final OAuthProperties oauth;

    private final ClientRegistrationProperties registration;

    private final RegistrationRateLimiter rateLimiter;

    public ClientRegistrationService(DynamicClientRepository clients, OAuthProperties oauth,
            ClientRegistrationProperties registration, RegistrationRateLimiter rateLimiter) {
        this.clients = clients;
        this.oauth = oauth;
        this.registration = registration;
        this.rateLimiter = rateLimiter;
    }

    /// 校验并登记一个新 client，返回 RFC 7591 §3.2.1 的响应体。
    ///
    /// @param sourceIp 限流用的来源地址（拿不到上下文时是 null，按 unknown 桶计）
    public ClientRegistrationResponse register(ClientRegistrationRequest request, String sourceIp) {
        if (!this.registration.isEnabled()) {
            throw new ClientRegistrationException(HttpStatus.NOT_FOUND, "not_found",
                    "dynamic client registration is disabled");
        }
        if (request == null) {
            throw invalidClientMetadata("a client metadata document is required");
        }
        if (!this.rateLimiter.tryAcquire(sourceIp)) {
            throw new ClientRegistrationException(HttpStatus.TOO_MANY_REQUESTS,
                    ClientRegistrationException.TOO_MANY_REQUESTS,
                    "too many client registrations from this address");
        }
        List<String> redirectUris = redirectUris(request.redirect_uris());
        String clientName = clientName(request.client_name());
        Set<AuthorizationGrantType> grants = grantTypes(request.grant_types());
        responseTypes(request.response_types());
        publicClient(request.token_endpoint_auth_method());
        ScopeTemplate template = scopeTemplate(request.scope());

        RegisteredClient client = build(redirectUris, clientName, grants, template);
        this.clients.save(client);
        return response(client, template);
    }

    private RegisteredClient build(List<String> redirectUris, String requestedName, Set<AuthorizationGrantType> grants,
            ScopeTemplate template) {
        String clientId = uniqueClientId();
        ClientSettings.Builder clientSettings = ClientSettings.builder()
                .requireProofKey(true)
                .requireAuthorizationConsent(true);
        // 没传 scope 的 client 显式登记成空模板（一个 cid 权限点都申请不到），
        // 不能退化成「没有这个键 = 不受模板约束」。
        clientSettings.setting(ScopeTemplate.SETTING_KEY,
                template == null ? ScopeTemplate.NONE.asString() : template.asString());
        RegisteredClient.Builder builder = RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(clientId)
                .clientIdIssuedAt(Instant.now())
                .clientName(requestedName == null ? clientId : requestedName)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .clientSettings(clientSettings.build())
                .tokenSettings(OAuthClientDefaults.tokenSettings(this.oauth));
        redirectUris.forEach(builder::redirectUri);
        grants.forEach(builder::authorizationGrantType);
        return builder.build();
    }

    private static ClientRegistrationResponse response(RegisteredClient client, ScopeTemplate template) {
        return new ClientRegistrationResponse(
                client.getClientId(),
                client.getClientIdIssuedAt().getEpochSecond(),
                List.copyOf(client.getRedirectUris()),
                grantTypeValues(client),
                List.of(RESPONSE_TYPE_CODE),
                ClientAuthenticationMethod.NONE.getValue(),
                client.getClientName(),
                template == null ? null : template.asString());
    }

    /// `RegisteredClient` 的 grant 集合是 Set，顺序不稳定；响应里按本项目固定的顺序输出
    /// （authorization_code 在前），客户端拿到的文档才是确定的。
    private static List<String> grantTypeValues(RegisteredClient client) {
        return List.of(AuthorizationGrantType.AUTHORIZATION_CODE, AuthorizationGrantType.REFRESH_TOKEN,
                DeviceGrant.GRANT_TYPE).stream()
                .filter(client.getAuthorizationGrantTypes()::contains)
                .map(AuthorizationGrantType::getValue)
                .toList();
    }

    private List<String> redirectUris(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            throw invalidRedirectUri("redirect_uris is required");
        }
        if (requested.size() > MAX_REDIRECT_URIS) {
            throw invalidRedirectUri("too many redirect_uris (max " + MAX_REDIRECT_URIS + ")");
        }
        List<String> result = new ArrayList<>(requested.size());
        for (String value : requested) {
            result.add(redirectUri(value));
        }
        return List.copyOf(result);
    }

    private static String redirectUri(String value) {
        if (!StringUtils.hasText(value)) {
            throw invalidRedirectUri("redirect_uris must not contain blank entries");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_REDIRECT_URI_LENGTH) {
            throw invalidRedirectUri("redirect_uri is too long: " + trimmed);
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        }
        catch (URISyntaxException ex) {
            throw invalidRedirectUri("redirect_uri is not a valid URI: " + trimmed);
        }
        if (!uri.isAbsolute() || uri.getHost() == null) {
            throw invalidRedirectUri("redirect_uri must be an absolute URI with a host: " + trimmed);
        }
        if (uri.getFragment() != null) {
            throw invalidRedirectUri("redirect_uri must not contain a fragment: " + trimmed);
        }
        String scheme = uri.getScheme();
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback(uri.getHost()))) {
            throw invalidRedirectUri("redirect_uri must use https (http is only allowed for loopback): " + trimmed);
        }
        return trimmed;
    }

    private static boolean isLoopback(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
    }

    private static String clientName(String requested) {
        if (!StringUtils.hasText(requested)) {
            return null;
        }
        String trimmed = requested.trim();
        if (trimmed.length() > MAX_CLIENT_NAME_LENGTH) {
            throw invalidClientMetadata("client_name is too long (max " + MAX_CLIENT_NAME_LENGTH + ")");
        }
        return trimmed;
    }

    private static Set<AuthorizationGrantType> grantTypes(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return new LinkedHashSet<>(List.of(AuthorizationGrantType.AUTHORIZATION_CODE,
                    AuthorizationGrantType.REFRESH_TOKEN, DeviceGrant.GRANT_TYPE));
        }
        Set<AuthorizationGrantType> grants = new LinkedHashSet<>();
        for (String value : requested) {
            if (!ALLOWED_GRANT_TYPES.contains(value)) {
                throw invalidClientMetadata("unsupported grant_types: " + value);
            }
            grants.add(new AuthorizationGrantType(value));
        }
        if (!grants.contains(AuthorizationGrantType.AUTHORIZATION_CODE)) {
            throw invalidClientMetadata("grant_types must include authorization_code");
        }
        return grants;
    }

    private static void responseTypes(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return;
        }
        if (!List.of(RESPONSE_TYPE_CODE).equals(requested)) {
            throw invalidClientMetadata("only the code response type is supported: " + requested);
        }
    }

    private static void publicClient(String requested) {
        if (requested == null || requested.isBlank()
                || ClientAuthenticationMethod.NONE.getValue().equals(requested)) {
            return;
        }
        throw invalidClientMetadata("only token_endpoint_auth_method=none is supported: " + requested);
    }

    private static ScopeTemplate scopeTemplate(String requested) {
        if (!StringUtils.hasText(requested)) {
            return null;
        }
        String normalized = requested.trim().replaceAll("\\s+", " ");
        try {
            return ScopeTemplate.parse(normalized);
        }
        catch (IllegalArgumentException ex) {
            throw invalidClientMetadata(ex.getMessage());
        }
    }

    private String uniqueClientId() {
        for (int attempt = 0; attempt < MAX_CLIENT_ID_ATTEMPTS; attempt++) {
            String candidate = randomClientId();
            if (this.clients.findByClientId(candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("failed to generate a unique client id");
    }

    private static String randomClientId() {
        byte[] bytes = new byte[MAX_CLIENT_ID_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static ClientRegistrationException invalidRedirectUri(String description) {
        return new ClientRegistrationException(HttpStatus.BAD_REQUEST,
                ClientRegistrationException.INVALID_REDIRECT_URI, description);
    }

    private static ClientRegistrationException invalidClientMetadata(String description) {
        return new ClientRegistrationException(HttpStatus.BAD_REQUEST,
                ClientRegistrationException.INVALID_CLIENT_METADATA, description);
    }
}
