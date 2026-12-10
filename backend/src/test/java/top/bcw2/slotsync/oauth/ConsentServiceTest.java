package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationCode;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;

import top.bcw2.slotsync.cp.client.ClientService;

/// 授权确认的业务规则（服务端确认页与 WebUI 授权页共用同一套判定）。
class ConsentServiceTest {

    private static final String POLICY = "{\"v\":1,\"retention\":{\"window\":\"1w\",\"min_age\":14400000000,"
            + "\"top\":5,\"rank\":\"age\",\"expire_checkpoint\":false,\"rescan_reclaimed\":false}}";

    private static final String REDIRECT_URI = "http://127.0.0.1:5173/oauth/callback";

    private final RegisteredClientRepository registeredClients = mock(RegisteredClientRepository.class);

    private final OAuth2AuthorizationConsentService consents = mock(OAuth2AuthorizationConsentService.class);

    private final OAuth2AuthorizationService authorizations = mock(OAuth2AuthorizationService.class);

    private final ClientService clients = mock(ClientService.class);

    private ConsentService service;

    @BeforeEach
    void setUp() {
        this.service = new ConsentService(this.registeredClients, this.consents, this.authorizations, this.clients,
                AuthorizationServerSettings.builder().build());
    }

    @Test
    void decodesBase64UrlPolicyExtensionParameter() {
        String policy = "{\"v\":1,\"retention\":{\"window\":\"7d\"}}";

        assertThat(ConsentService.decodePolicy(authorizationRequest(policy))).isEqualTo(policy);
    }

    @Test
    void decodePolicyReturnsNullWhenParameterMissingOrInvalid() {
        assertThat(ConsentService.decodePolicy(authorizationRequest(null))).isNull();
        OAuth2AuthorizationRequest invalid = OAuth2AuthorizationRequest.authorizationCode()
                .clientId("webui")
                .authorizationUri("http://127.0.0.1:8080/oauth2/authorize")
                .redirectUri(REDIRECT_URI)
                .scopes(Set.of("client:alice:read"))
                .state("state-1")
                .additionalParameters(Map.of(ConsentService.POLICY_PARAMETER, "%%% not base64 %%%"))
                .build();
        assertThat(ConsentService.decodePolicy(invalid)).isNull();
    }

    @Test
    void pendingGroupsScopesByCid() {
        stubPending(Set.of("client:alice:read", "client:alice:write", "client:bob:read"));

        ConsentService.Pending pending = this.service.pending("webui", "state-1", "u1");

        assertThat(pending.clientId()).isEqualTo("webui");
        assertThat(pending.clientName()).isEqualTo("SlotSync WebUI");
        assertThat(pending.permissions()).extracting(ConsentService.CidPermission::cid)
                .containsExactly("alice", "bob");
        assertThat(pending.permissions().get(0).read()).isTrue();
        assertThat(pending.permissions().get(0).write()).isTrue();
        assertThat(pending.permissions().get(1).write()).isFalse();
    }

    @Test
    void pendingRejectsMismatchedClientId() {
        stubPending(Set.of("client:alice:read"));

        assertThatThrownBy(() -> this.service.pending("other", "state-1", "u1"))
                .isInstanceOf(ConsentException.class)
                .hasMessageContaining("client_id");
    }

    @Test
    void approveRejectsScopesOutsideTheRequest() {
        stubPending(Set.of("client:alice:read"));

        assertThatThrownBy(() -> this.service.approve("webui", "state-1",
                List.of("client:alice:read", "client:mallory:write"), null, "u1"))
                .isInstanceOf(ConsentException.class)
                .hasMessageContaining("client:mallory:write");

        verify(this.clients, never()).create(eq("u1"), eq("mallory"), any());
    }

    @Test
    void approveRejectsScopesThatAreNotCidPermissions() {
        stubPending(Set.of("client:alice:read", "profile"));

        assertThatThrownBy(() -> this.service.approve("webui", "state-1", List.of("profile"), null, "u1"))
                .isInstanceOf(ConsentException.class)
                .hasMessageContaining("cid 权限点");
    }

    @Test
    void approveAddsOpenidScope() {
        stubPending(Set.of("client:alice:read", "openid"));
        when(this.clients.exists("u1", "alice")).thenReturn(true);

        ConsentService.Approval approved = this.service.approve("webui", "state-1",
                List.of("client:alice:read"), null, "u1");

        assertThat(approved.scopes()).containsExactlyInAnyOrder("client:alice:read", "openid");
    }

    @Test
    void approveRequiresAtLeastOneScope() {
        stubPending(Set.of("client:alice:read"));

        assertThatThrownBy(() -> this.service.approve("webui", "state-1", List.of(), null, "u1"))
                .isInstanceOf(ConsentException.class)
                .hasMessageContaining("至少选择一项");
    }

    @Test
    void approveCreatesMissingCidWithThePolicy() {
        stubPending(Set.of("client:alice:read"));
        when(this.clients.exists("u1", "alice")).thenReturn(false);

        ConsentService.Approval approved = this.service.approve("webui", "state-1",
                List.of("client:alice:read"), POLICY, "u1");

        verify(this.clients).create("u1", "alice", POLICY);
        assertThat(approved.createdCids()).containsExactly("alice");
        assertThat(approved.existingCids()).isEmpty();
    }

    @Test
    void approveKeepsTheSavedPolicyOfRegisteredCids() {
        stubPending(Set.of("client:alice:read"));
        when(this.clients.exists("u1", "alice")).thenReturn(true);

        ConsentService.Approval approved = this.service.approve("webui", "state-1",
                List.of("client:alice:read"), POLICY, "u1");

        // 已登记的 cid 沿用自己已保存的策略：授权页不覆盖它，也不需要策略。
        verify(this.clients, never()).create(any(), any(), any());
        assertThat(approved.createdCids()).isEmpty();
        assertThat(approved.existingCids()).containsExactly("alice");
    }

    @Test
    void pendingFlagsAlreadyRegisteredCids() {
        stubPending(Set.of("client:alice:read", "client:bob:read"));
        when(this.clients.exists("u1", "alice")).thenReturn(true);
        when(this.clients.exists("u1", "bob")).thenReturn(false);

        ConsentService.Pending pending = this.service.pending("webui", "state-1", "u1");

        assertThat(pending.permissions()).extracting(ConsentService.CidPermission::existing)
                .containsExactly(true, false);
    }

    @Test
    void approveRefusesToCreateCidWithoutPolicy() {
        stubPending(Set.of("client:alice:read"));
        when(this.clients.exists("u1", "alice")).thenReturn(false);

        assertThatThrownBy(() -> this.service.approve("webui", "state-1", List.of("client:alice:read"), null, "u1"))
                .isInstanceOf(ConsentException.class)
                .hasMessageContaining("策略");
    }

    @Test
    void denyRemovesThePendingAuthorizationAndBuildsTheRedirect() {
        OAuth2Authorization authorization = stubPending(Set.of("client:alice:read"));

        String redirect = this.service.deny("webui", "state-1");

        assertThat(redirect).startsWith(REDIRECT_URI).contains("error=access_denied").contains("state=state-1");
        verify(this.authorizations).remove(authorization);
    }

    private OAuth2Authorization stubPending(Set<String> scopes) {
        RegisteredClient registeredClient = RegisteredClient.withId("rc-1")
                .clientId("webui")
                .clientName("SlotSync WebUI")
                .redirectUri(REDIRECT_URI)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .build();
        when(this.registeredClients.findByClientId("webui")).thenReturn(registeredClient);
        OAuth2AuthorizationRequest request = OAuth2AuthorizationRequest.authorizationCode()
                .clientId("webui")
                .authorizationUri("http://127.0.0.1:8080/oauth2/authorize")
                .redirectUri(REDIRECT_URI)
                .scopes(scopes)
                .state("state-1")
                .build();
        OAuth2Authorization authorization = OAuth2Authorization.withRegisteredClient(registeredClient)
                .principalName("u1")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .attribute(OAuth2AuthorizationRequest.class.getName(), request)
                .token(new OAuth2AuthorizationCode("state-1", Instant.now(), Instant.now().plusSeconds(300)))
                .build();
        when(this.authorizations.findByToken(eq("state-1"), any(OAuth2TokenType.class))).thenReturn(authorization);
        return authorization;
    }

    private static OAuth2AuthorizationRequest authorizationRequest(String policyJson) {
        OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.authorizationCode()
                .clientId("webui")
                .authorizationUri("http://127.0.0.1:8080/oauth2/authorize")
                .redirectUri(REDIRECT_URI)
                .scopes(Set.of("client:alice:read"))
                .state("state-1");
        if (policyJson != null) {
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(policyJson.getBytes(StandardCharsets.UTF_8));
            builder.additionalParameters(Map.of(ConsentService.POLICY_PARAMETER, encoded));
        }
        return builder.build();
    }
}
