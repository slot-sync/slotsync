package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

// import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;

class PublicClientIdAuthenticationConverterTest {

    private final PublicClientIdAuthenticationConverter converter = new PublicClientIdAuthenticationConverter();

    @Test
    void convertsRefreshTokenRequestToPublicClientAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/oauth2/token");
        request.setServletPath("/oauth2/token");
        request.addParameter("grant_type", "refresh_token");
        request.addParameter("refresh_token", "refresh-abc");
        request.addParameter("client_id", "webui");

        Authentication authentication = this.converter.convert(request);

        assertThat(authentication).isNotNull();
        assertThat(authentication.getPrincipal()).isEqualTo("webui");
        assertThat(((org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken)
                authentication).getAdditionalParameters()).containsEntry("refresh_token", "refresh-abc");
    }

    @Test
    void convertsRevocationRequestToPublicClientAuthentication() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/oauth2/revoke");
        request.setServletPath("/oauth2/revoke");
        request.addParameter("token", "opaque-token");
        request.addParameter("client_id", "webui");

        assertThat(this.converter.convert(request)).isNotNull();
    }

    @Test
    void leavesPkceCodeExchangeToFramework() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/oauth2/token");
        request.setServletPath("/oauth2/token");
        request.addParameter("grant_type", "authorization_code");
        request.addParameter("code", "code-1");
        request.addParameter("code_verifier", "verifier-1");
        request.addParameter("client_id", "webui");

        assertThat(this.converter.convert(request)).isNull();
    }

    @Test
    void ignoresRequestsWithoutClientIdOrCarrier() {
        MockHttpServletRequest noClientId = new MockHttpServletRequest("POST", "/oauth2/token");
        noClientId.setServletPath("/oauth2/token");
        noClientId.addParameter("grant_type", "refresh_token");
        assertThat(this.converter.convert(noClientId)).isNull();

        MockHttpServletRequest noCarrier = new MockHttpServletRequest("POST", "/oauth2/token");
        noCarrier.setServletPath("/oauth2/token");
        noCarrier.addParameter("grant_type", "authorization_code");
        noCarrier.addParameter("client_id", "webui");
        assertThat(this.converter.convert(noCarrier)).isNull();
    }
}