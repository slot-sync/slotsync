package top.bcw2.slotsync.oauth;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.web.authentication.AuthenticationConverter;
import org.springframework.util.StringUtils;

/// Converts only device_code grant requests; every other grant falls through
/// to the stock SAS converters.
public class DeviceGrantAuthenticationConverter implements AuthenticationConverter {
    @Override
    public Authentication convert(HttpServletRequest request) {
        String grantType = request.getParameter(OAuth2ParameterNames.GRANT_TYPE);
        if (!DeviceGrant.GRANT_TYPE_VALUE.equals(grantType)) return null;
        String deviceCode = request.getParameter(OAuth2ParameterNames.DEVICE_CODE);
        if (!StringUtils.hasText(deviceCode)) return null;
        Authentication clientPrincipal = SecurityContextHolder.getContext().getAuthentication();
        return new DeviceGrantAuthenticationToken(clientPrincipal, deviceCode);
    }
}
