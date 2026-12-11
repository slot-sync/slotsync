package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;

class HashedTokenIntrospectorTest {

    private final OAuth2AuthorizationService authorizationService = mock(OAuth2AuthorizationService.class);
    private final TokenUsageRecorder usage = mock(TokenUsageRecorder.class);
    private final HashedTokenIntrospector introspector =
            new HashedTokenIntrospector(this.authorizationService, this.usage);

    @Test
    void successfulIntrospectionExposesScopesAndRecordsTheUsage() {
        OAuth2Authorization authorization = authorization(true);
        when(this.authorizationService.findByToken("raw-token", OAuth2TokenType.ACCESS_TOKEN))
                .thenReturn(authorization);

        OAuth2AuthenticatedPrincipal principal = this.introspector.introspect("raw-token");

        assertThat(principal.getAttributes()).containsEntry("sub", "alice");
        assertThat(principal.getAttributes()).containsEntry("client_id", "client-1");
        assertThat(principal.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("SCOPE_dp.read");
        verify(this.usage).record(eq("auth-1"), any(Instant.class));
    }

    @Test
    void unknownTokenIsRejectedAndNothingIsRecorded() {
        when(this.authorizationService.findByToken("nope", OAuth2TokenType.ACCESS_TOKEN)).thenReturn(null);

        assertThatThrownBy(() -> this.introspector.introspect("nope"))
                .isInstanceOf(BadOpaqueTokenException.class);
        verify(this.usage, never()).record(any(), any());
    }

    @Test
    void revokedTokenIsRejectedAndNothingIsRecorded() {
        OAuth2Authorization authorization = authorization(false);
        when(this.authorizationService.findByToken("revoked", OAuth2TokenType.ACCESS_TOKEN))
                .thenReturn(authorization);

        assertThatThrownBy(() -> this.introspector.introspect("revoked"))
                .isInstanceOf(BadOpaqueTokenException.class);
        verify(this.usage, never()).record(any(), any());
    }

//     @SuppressWarnings("unchecked")
    private static OAuth2Authorization authorization(boolean active) {
        OAuth2Authorization.Token<OAuth2AccessToken> token = mock(OAuth2Authorization.Token.class);
        when(token.getToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "raw-token",
                Instant.now(), Instant.now().plusSeconds(60), Set.of("dp.read")));
        when(token.isActive()).thenReturn(active);

        OAuth2Authorization authorization = mock(OAuth2Authorization.class);
        when(authorization.getAccessToken()).thenReturn(token);
        when(authorization.getId()).thenReturn("auth-1");
        when(authorization.getPrincipalName()).thenReturn("alice");
        when(authorization.getRegisteredClientId()).thenReturn("client-1");
        return authorization;
    }
}
