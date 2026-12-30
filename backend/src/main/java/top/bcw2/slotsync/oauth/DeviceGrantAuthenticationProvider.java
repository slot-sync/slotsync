package top.bcw2.slotsync.oauth;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.OAuth2Token;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AccessTokenAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.token.DefaultOAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

/// Exchanges an approved device_code for the same opaque access/refresh token
/// pair issued by the authorization-code flow. Device codes are single-use.
public class DeviceGrantAuthenticationProvider implements AuthenticationProvider {
    private final DeviceAuthorizationService devices;
    private final DeviceAuthorizationRepository repository;
    private final OAuth2AuthorizationService authorizationService;
    private final OAuth2TokenGenerator<OAuth2Token> tokenGenerator;

    @SuppressWarnings("unchecked")
    public DeviceGrantAuthenticationProvider(DeviceAuthorizationService devices,
            DeviceAuthorizationRepository repository, OAuth2AuthorizationService authorizationService,
            OAuth2TokenGenerator<?> tokenGenerator) {
        this.devices = devices;
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.tokenGenerator = (OAuth2TokenGenerator<OAuth2Token>) tokenGenerator;
    }

    @Override
    public Authentication authenticate(Authentication authentication) throws AuthenticationException {
        DeviceGrantAuthenticationToken grant = (DeviceGrantAuthenticationToken) authentication;
        if (!(grant.getPrincipal() instanceof OAuth2ClientAuthenticationToken clientAuthentication)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }
        RegisteredClient registeredClient = clientAuthentication.getRegisteredClient();
        if (!registeredClient.getAuthorizationGrantTypes().contains(DeviceGrant.GRANT_TYPE)) {
            throw error(OAuth2ErrorCodes.UNAUTHORIZED_CLIENT, "Client is not registered for the device_code grant");
        }
        DeviceAuthorizationService.Poll poll = this.devices.poll(registeredClient.getClientId(), grant.deviceCode());
        DeviceAuthorizationRepository.DeviceAuthorization device = poll.authorization();
        if (poll.slowDown()) throw error("slow_down", "Polling is faster than the advertised interval");
        if (device.isExpired(Instant.now())) throw error("expired_token", "The device_code has expired");
        switch (device.status()) {
            case PENDING -> throw error("authorization_pending", "The user has not approved the request yet");
            case DENIED -> throw error(OAuth2ErrorCodes.ACCESS_DENIED, "The user denied the request");
            case CONSUMED -> throw error(OAuth2ErrorCodes.INVALID_GRANT, "The device_code was already used");
            case APPROVED -> {
                // continue below
            }
        }
        if (!this.repository.consume(device.id())) {
            throw error(OAuth2ErrorCodes.INVALID_GRANT, "The device_code was already used");
        }

        Authentication principal = UsernamePasswordAuthenticationToken.unauthenticated(
                device.principalName(), "");
        OAuth2AccessToken accessToken = (OAuth2AccessToken) generate(grant, registeredClient, principal,
                device.approvedScopes(), OAuth2TokenType.ACCESS_TOKEN);
        OAuth2RefreshToken refreshToken = registeredClient.getAuthorizationGrantTypes()
                .contains(org.springframework.security.oauth2.core.AuthorizationGrantType.REFRESH_TOKEN)
                ? (OAuth2RefreshToken) generate(grant, registeredClient, principal, device.approvedScopes(),
                        OAuth2TokenType.REFRESH_TOKEN) : null;

        OAuth2Authorization.Builder authorization = OAuth2Authorization.withRegisteredClient(registeredClient)
                .id(UUID.randomUUID().toString())
                .principalName(device.principalName())
                .authorizationGrantType(DeviceGrant.GRANT_TYPE)
                .authorizedScopes(device.approvedScopes())
                .token(accessToken);
        if (refreshToken != null) authorization.token(refreshToken);
        this.authorizationService.save(authorization.build());

        return new OAuth2AccessTokenAuthenticationToken(registeredClient, clientAuthentication,
                accessToken, refreshToken, Map.of("scope", String.join(" ", device.approvedScopes())));
    }

    private OAuth2Token generate(DeviceGrantAuthenticationToken grant, RegisteredClient registeredClient,
            Authentication principal, java.util.Set<String> scopes, OAuth2TokenType tokenType) {
        OAuth2TokenContext context = DefaultOAuth2TokenContext.builder()
                .registeredClient(registeredClient)
                .principal(principal)
                .authorizationServerContext(AuthorizationServerContextHolder.getContext())
                .authorizedScopes(scopes)
                .tokenType(tokenType)
                .authorizationGrantType(DeviceGrant.GRANT_TYPE)
                .authorizationGrant(grant)
                .build();
        OAuth2Token token = this.tokenGenerator.generate(context);
        if (token == null) throw new OAuth2AuthenticationException(OAuth2ErrorCodes.SERVER_ERROR);
        return token;
    }

    @Override
    public boolean supports(Class<?> authentication) {
        return DeviceGrantAuthenticationToken.class.isAssignableFrom(authentication);
    }

    private static OAuth2AuthenticationException error(String code, String description) {
        return new OAuth2AuthenticationException(new OAuth2Error(code, description, null));
    }
}
