package top.bcw2.slotsync.oauth;

import java.util.function.Consumer;

import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationServerMetadata;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.oidc.OidcProviderConfiguration;
import org.springframework.web.util.UriComponentsBuilder;

/// RFC 8414 / OIDC discovery for the RFC 8628 device authorization endpoint.
final class DeviceMetadata {
    private DeviceMetadata() {
    }

    static Consumer<OAuth2AuthorizationServerMetadata.Builder> authorizationServer() {
        return metadata -> {
            metadata.grantType(DeviceGrant.GRANT_TYPE_VALUE);
            String endpoint = endpoint();
            if (endpoint != null) metadata.deviceAuthorizationEndpoint(endpoint);
        };
    }

    static Consumer<OidcProviderConfiguration.Builder> openid() {
        return metadata -> {
            String endpoint = endpoint();
            if (endpoint != null) metadata.claim("device_authorization_endpoint", endpoint);
        };
    }

    private static String endpoint() {
        AuthorizationServerContext context = AuthorizationServerContextHolder.getContext();
        if (context == null || context.getIssuer() == null) return null;
        return UriComponentsBuilder.fromUriString(context.getIssuer())
                .path(DeviceGrant.DEVICE_AUTHORIZATION_ENDPOINT).build().toUriString();
    }
}
