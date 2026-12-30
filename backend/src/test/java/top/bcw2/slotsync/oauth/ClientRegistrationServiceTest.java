package top.bcw2.slotsync.oauth;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// RFC 7591 注册校验：公开客户端形态、redirect_uri 口径、scope 模板、限流与开关。
class ClientRegistrationServiceTest {

    private static final String LOOPBACK = "http://127.0.0.1:47291/callback";

    private final FakeClients clients = new FakeClients();

    private final OAuthProperties oauth = new OAuthProperties();

    private final ClientRegistrationProperties registration = new ClientRegistrationProperties();

    private ClientRegistrationService service(int perHour) {
        return new ClientRegistrationService(this.clients, this.oauth, this.registration,
                new RegistrationRateLimiter(perHour));
    }

    @Test
    void registersPublicClientWithServerDefaults() {
        ClientRegistrationResponse response = service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null, null), "10.0.0.1");

        RegisteredClient stored = this.clients.only();
        assertThat(response.client_id()).isNotEmpty().doesNotContain("+", "/", "=");
        assertThat(response.client_id_issued_at())
                .isBetween(Instant.now().minusSeconds(60).getEpochSecond(), Instant.now().getEpochSecond());
        assertThat(response.redirect_uris()).containsExactly(LOOPBACK);
        assertThat(response.grant_types())
                .containsExactly(AuthorizationGrantType.AUTHORIZATION_CODE.getValue(),
                        AuthorizationGrantType.REFRESH_TOKEN.getValue(), DeviceGrant.GRANT_TYPE_VALUE);
        assertThat(response.response_types()).containsExactly("code");
        assertThat(response.token_endpoint_auth_method()).isEqualTo(ClientAuthenticationMethod.NONE.getValue());
        assertThat(response.client_name()).isEqualTo(response.client_id());
        assertThat(response.scope()).isNull();

        assertThat(stored.getClientAuthenticationMethods()).containsExactly(ClientAuthenticationMethod.NONE);
        assertThat(stored.getClientSettings().isRequireProofKey()).isTrue();
        assertThat(stored.getClientSettings().isRequireAuthorizationConsent()).isTrue();
        // 没传 scope 的 client 显式登记成空模板（fail closed）：授权时一个 cid 权限点都申请不到
        assertThat(ScopeTemplate.of(stored)).isSameAs(ScopeTemplate.NONE);
        assertThat(ScopeTemplate.of(stored).allows("client:anything:read")).isFalse();
        assertThat(stored.getScopes()).isEmpty();
    }

    @Test
    void keepsClientNameAndScopeTemplate() {
        ClientRegistrationResponse response = service(100).register(
                new ClientRegistrationRequest(List.of("https://app.example.com/cb"), "Slotsync CLI",
                        List.of("authorization_code"), List.of("code"), "none",
                        "client:*:read client:team-x:write"), "10.0.0.1");

        assertThat(response.client_name()).isEqualTo("Slotsync CLI");
        assertThat(response.scope()).isEqualTo("client:*:read client:team-x:write");

        RegisteredClient stored = this.clients.only();
        ScopeTemplate template = ScopeTemplate.of(stored);
        assertThat(template).isNotNull();
        assertThat(template.allows("client:anything:read")).isTrue();
        assertThat(template.allows("client:team-x:write")).isTrue();
        assertThat(template.allows("client:team-x:read")).isTrue();
        assertThat(template.allows("client:other:write")).isFalse();
    }

    @Test
    void assignsFreshClientIdPerRegistration() {
        ClientRegistrationService service = service(100);
        String first = service
                .register(new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null, null), "10.0.0.1")
                .client_id();
        String second = service
                .register(new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null, null), "10.0.0.1")
                .client_id();

        assertThat(first).isNotEqualTo(second);
        assertThat(this.clients.size()).isEqualTo(2);
    }

    @Test
    void rejectsMissingRedirectUris() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(null, null, null, null, null, null), "10.0.0.1"),
                ClientRegistrationException.INVALID_REDIRECT_URI);
    }

    @Test
    void rejectsPlainHttpRedirectOutsideLoopback() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of("http://app.example.com/cb"), null, null, null, null, null),
                "10.0.0.1"), ClientRegistrationException.INVALID_REDIRECT_URI);
    }

    @Test
    void rejectsRedirectUriWithFragment() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of("https://app.example.com/cb#frag"), null, null, null, null, null),
                "10.0.0.1"), ClientRegistrationException.INVALID_REDIRECT_URI);
    }

    @Test
    void rejectsRelativeRedirectUri() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of("/callback"), null, null, null, null, null), "10.0.0.1"),
                ClientRegistrationException.INVALID_REDIRECT_URI);
    }

    @Test
    void rejectsGrantTypesWithoutAuthorizationCode() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null, List.of("refresh_token"), null, null, null),
                "10.0.0.1"), ClientRegistrationException.INVALID_CLIENT_METADATA);
    }

    @Test
    void rejectsUnsupportedGrantType() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null,
                        List.of("authorization_code", "client_credentials"), null, null, null),
                "10.0.0.1"), ClientRegistrationException.INVALID_CLIENT_METADATA);
    }

    @Test
    void rejectsConfidentialClientAuthentication() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, "client_secret_basic", null),
                "10.0.0.1"), ClientRegistrationException.INVALID_CLIENT_METADATA);
    }

    @Test
    void rejectsInvalidScopeTemplate() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null, "client:*:admin"),
                "10.0.0.1"), ClientRegistrationException.INVALID_CLIENT_METADATA);
    }

    @Test
    void rejectsTooLongClientName() {
        assertError(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), "a".repeat(201), null, null, null, null),
                "10.0.0.1"), ClientRegistrationException.INVALID_CLIENT_METADATA);
    }

    @Test
    void rateLimitsBySourceAddress() {
        ClientRegistrationService service = service(2);
        ClientRegistrationRequest request = new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null,
                null);
        service.register(request, "10.0.0.1");
        service.register(request, "10.0.0.1");
        assertThatThrownBy(() -> service.register(request, "10.0.0.1"))
                .isInstanceOfSatisfying(ClientRegistrationException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(ex.getError()).isEqualTo(ClientRegistrationException.TOO_MANY_REQUESTS);
                });
        // 另一个来源不受影响
        assertThat(service.register(request, "10.0.0.2").client_id()).isNotEmpty();
    }

    @Test
    void returnsNotFoundWhenRegistrationDisabled() {
        this.registration.setEnabled(false);
        assertThatThrownBy(() -> service(100).register(
                new ClientRegistrationRequest(List.of(LOOPBACK), null, null, null, null, null), "10.0.0.1"))
                .isInstanceOfSatisfying(ClientRegistrationException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(this.clients.size()).isZero();
    }

    private static void assertError(Runnable action, String expectedError) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ClientRegistrationException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.getError()).isEqualTo(expectedError);
                    assertThat(ex.getDescription()).isNotBlank();
                });
    }

    private static final class FakeClients implements DynamicClientRepository {

        private final Map<String, RegisteredClient> byId = new LinkedHashMap<>();

        @Override
        public void save(RegisteredClient registeredClient) {
            this.byId.put(registeredClient.getId(), registeredClient);
        }

        @Override
        public Optional<RegisteredClient> findByClientId(String clientId) {
            return this.byId.values().stream()
                    .filter(client -> client.getClientId().equals(clientId))
                    .findFirst();
        }

        @Override
        public Optional<RegisteredClient> findById(String id) {
            return Optional.ofNullable(this.byId.get(id));
        }

        RegisteredClient only() {
            return this.byId.values().iterator().next();
        }

        int size() {
            return this.byId.size();
        }
    }
}
