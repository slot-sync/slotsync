package top.bcw2.slotsync.oauth;

import org.springframework.security.oauth2.core.AuthorizationGrantType;

/// RFC 8628 device authorization grant shared by client registration, metadata
/// and the token endpoint.
public final class DeviceGrant {
    public static final String GRANT_TYPE_VALUE = "urn:ietf:params:oauth:grant-type:device_code";
    public static final AuthorizationGrantType GRANT_TYPE = new AuthorizationGrantType(GRANT_TYPE_VALUE);
    public static final String DEVICE_AUTHORIZATION_ENDPOINT = "/oauth2/device_authorization";

    private DeviceGrant() {
    }
}
