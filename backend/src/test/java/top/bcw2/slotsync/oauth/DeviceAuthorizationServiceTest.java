package top.bcw2.slotsync.oauth;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

import top.bcw2.slotsync.cp.client.ClientService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeviceAuthorizationServiceTest {
    private final DeviceAuthorizationRepository repository = mock(DeviceAuthorizationRepository.class);
    private final RegisteredClientRepository clients = mock(RegisteredClientRepository.class);
    private final OAuth2AuthorizationConsentService consents = mock(OAuth2AuthorizationConsentService.class);
    private final ClientService namespaces = mock(ClientService.class);
    private final DeviceAuthorizationService service = new DeviceAuthorizationService(repository, clients, consents,
            namespaces);

    private final RegisteredClient client = RegisteredClient.withId("client")
            .clientId("cli")
            .clientName("Living room CLI")
            .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
            .authorizationGrantType(DeviceGrant.GRANT_TYPE)
            .redirectUri("http://127.0.0.1/callback")
            .build();

    @BeforeEach
    void setUp() {
        when(this.clients.findByClientId("cli")).thenReturn(this.client);
        AuthorizationServerContextHolder.setContext(org.mockito.Mockito.mock(AuthorizationServerContext.class));
    }

    @AfterEach
    void tearDown() {
        AuthorizationServerContextHolder.resetContext();
    }

    @Test
    void startStoresOnlyDeviceCodeHashAndReturnsCompleteVerificationUri() {
        DeviceAuthorizationService.Start start = this.service.start("cli",
                List.of("client:app:read", "client:app:write"), "https://gw.example");
        assertThat(start.userCode()).hasSize(8);
        assertThat(start.verificationUriComplete())
                .isEqualTo("https://gw.example/device?code="
                        + DeviceAuthorizationService.formatUserCode(start.userCode()));

        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        verify(this.repository).insert(hash.capture(), eq(start.userCode()), eq("cli"),
                eq(Set.of("client:app:read", "client:app:write")), any(), any(), any());
        assertThat(hash.getValue()).isEqualTo(DeviceAuthorizationService.hash(start.deviceCode()));
        assertThat(hash.getValue()).isNotEqualTo(start.deviceCode());
    }

    @Test
    void startRejectsClientWithoutTheDeviceGrant() {
        RegisteredClient authorizationCodeOnly = RegisteredClient.from(this.client)
                .authorizationGrantTypes(grants -> grants.clear())
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .build();
        when(this.clients.findByClientId("cli")).thenReturn(authorizationCodeOnly);

        assertThatThrownBy(() -> this.service.start("cli", List.of("client:app:read"), "https://gw.example"))
                .isInstanceOf(DeviceAuthorizationService.DeviceFlowException.class)
                .hasMessageContaining("device_code grant");
    }

    @Test
    void startRejectsScopesOutsideTheRegistrationTemplate() {
        RegisteredClient restricted = RegisteredClient.from(this.client)
                .clientSettings(org.springframework.security.oauth2.server.authorization.settings.ClientSettings
                        .builder().setting(ScopeTemplate.SETTING_KEY, "client:allowed*:write").build())
                .build();
        when(this.clients.findByClientId("cli")).thenReturn(restricted);
        assertThatThrownBy(() -> this.service.start("cli", List.of("client:other:read"), "https://gw.example"))
                .isInstanceOf(DeviceAuthorizationService.DeviceFlowException.class)
                .hasMessageContaining("scope template");
    }

    @Test
    void approvalCreatesMissingCidAndMarksTheDeviceApproved() {
        DeviceAuthorizationRepository.DeviceAuthorization device = device(
                DeviceAuthorizationRepository.Status.PENDING);
        when(this.repository.findByUserCode("ABCD2345")).thenReturn(java.util.Optional.of(device));
        when(this.namespaces.exists("user", "app")).thenReturn(false);
        when(this.repository.decide(eq("device"), eq(DeviceAuthorizationRepository.Status.APPROVED), any(), any()))
                .thenReturn(true);

        this.service.approve("ABCD-2345", Set.of("client:app:read"), "{policy}", "user");

        verify(this.namespaces).create("user", "app", "{policy}");
        verify(this.repository).decide("device", DeviceAuthorizationRepository.Status.APPROVED,
                "user", Set.of("client:app:read"));
        verify(this.consents).save(any());
    }

    @Test
    void pendingAndDenialUseTheNormalizedHumanCode() {
        DeviceAuthorizationRepository.DeviceAuthorization device = device(
                DeviceAuthorizationRepository.Status.PENDING);
        when(this.repository.findByUserCode("ABCD2345")).thenReturn(java.util.Optional.of(device));
        when(this.namespaces.exists("user", "app")).thenReturn(true);
        DeviceAuthorizationService.Pending pending = this.service.pending("abcd-2345", "user");
        assertThat(pending.userCode()).isEqualTo("ABCD-2345");
        assertThat(pending.permissions()).hasSize(1);
        when(this.repository.decide(eq("device"), eq(DeviceAuthorizationRepository.Status.DENIED), any(), any()))
                .thenReturn(true);

        this.service.deny("ABCD2345", "user");
        verify(this.repository).decide("device", DeviceAuthorizationRepository.Status.DENIED,
                "user", Set.of());
    }

    @Test
    void pollingThrottlesOnlyRequestsInsideTheAdvertisedInterval() {
        Instant now = Instant.now();
        DeviceAuthorizationRepository.DeviceAuthorization device = new DeviceAuthorizationRepository.DeviceAuthorization(
                "device", "cli", Set.of("client:app:read"), null,
                DeviceAuthorizationRepository.Status.PENDING, null, Set.of(), now.minusSeconds(60),
                now.plusSeconds(600), now.minusSeconds(1));
        when(this.repository.findByDeviceCodeHash(DeviceAuthorizationService.hash("secret")))
                .thenReturn(java.util.Optional.of(device));
        assertThat(this.service.poll("cli", "secret").slowDown()).isTrue();
    }

    @Test
    void approvedDeviceCodeExchangesExactlyOnceForTokens() {
        DeviceAuthorizationService devices = mock(DeviceAuthorizationService.class);
        DeviceAuthorizationRepository.DeviceAuthorization device = device(
                DeviceAuthorizationRepository.Status.APPROVED);
        when(devices.poll("cli", "secret")).thenReturn(new DeviceAuthorizationService.Poll(device, false));
        when(this.repository.consume("device")).thenReturn(true);
        OAuth2AuthorizationService authorizations = mock(OAuth2AuthorizationService.class);
        OAuth2TokenGenerator<OAuth2Token> generator = context -> {
            Instant now = Instant.now();
            if (OAuth2TokenType.ACCESS_TOKEN.equals(context.getTokenType())) {
                return new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "access", now,
                        now.plusSeconds(300));
            }
            return new OAuth2RefreshToken("refresh", now);
        };
        DeviceGrantAuthenticationProvider provider = new DeviceGrantAuthenticationProvider(devices,
                this.repository, authorizations, generator);
        OAuth2ClientAuthenticationToken clientAuthentication = new OAuth2ClientAuthenticationToken(this.client,
                ClientAuthenticationMethod.NONE, null);

        OAuth2AccessTokenAuthenticationToken result = (OAuth2AccessTokenAuthenticationToken) provider.authenticate(
                new DeviceGrantAuthenticationToken(clientAuthentication, "secret"));

        assertThat(result.getAccessToken().getTokenValue()).isEqualTo("access");
        assertThat(result.getRefreshToken().getTokenValue()).isEqualTo("refresh");
        ArgumentCaptor<OAuth2Authorization> saved = ArgumentCaptor.forClass(OAuth2Authorization.class);
        verify(authorizations).save(saved.capture());
        assertThat(saved.getValue().getPrincipalName()).isEqualTo("user");
        assertThat(saved.getValue().getAuthorizedScopes()).containsExactly("client:app:read");
        assertThat(saved.getValue().getAuthorizationGrantType()).isEqualTo(DeviceGrant.GRANT_TYPE);
    }

    @Test
    void pendingDeviceCodeReturnsRfc8628PendingError() {
        DeviceAuthorizationService devices = mock(DeviceAuthorizationService.class);
        when(devices.poll("cli", "secret")).thenReturn(new DeviceAuthorizationService.Poll(device(
                DeviceAuthorizationRepository.Status.PENDING), false));
        DeviceGrantAuthenticationProvider provider = new DeviceGrantAuthenticationProvider(devices,
                this.repository, mock(OAuth2AuthorizationService.class), context -> null);
        OAuth2ClientAuthenticationToken clientAuthentication = new OAuth2ClientAuthenticationToken(this.client,
                ClientAuthenticationMethod.NONE, null);
        assertThatThrownBy(() -> provider.authenticate(
                new DeviceGrantAuthenticationToken(clientAuthentication, "secret")))
                .isInstanceOfSatisfying(OAuth2AuthenticationException.class, error ->
                        assertThat(error.getError().getErrorCode()).isEqualTo("authorization_pending"));
    }

    private DeviceAuthorizationRepository.DeviceAuthorization device(
            DeviceAuthorizationRepository.Status status) {
        Instant now = Instant.now();
        return new DeviceAuthorizationRepository.DeviceAuthorization("device", "cli",
                Set.of("client:app:read"), null, status, "user", Set.of("client:app:read"),
                now.minusSeconds(60), now.plusSeconds(600), null);
    }
}
