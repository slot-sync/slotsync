package top.bcw2.slotsync.oauth;

import java.util.Map;

import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationGrantAuthenticationToken;

/// Authentication for RFC 8628's device_code token request.
public class DeviceGrantAuthenticationToken extends OAuth2AuthorizationGrantAuthenticationToken {
    public DeviceGrantAuthenticationToken(Authentication clientPrincipal, String deviceCode) {
        super(DeviceGrant.GRANT_TYPE, clientPrincipal, Map.of(OAuth2ParameterNames.DEVICE_CODE, deviceCode));
    }

    public String deviceCode() {
        return (String) getAdditionalParameters().get(OAuth2ParameterNames.DEVICE_CODE);
    }
}
