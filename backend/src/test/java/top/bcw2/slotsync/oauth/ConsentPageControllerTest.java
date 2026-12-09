package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

class ConsentPageControllerTest {

    @Test
    void decodesBase64UrlPolicyExtensionParameter() {
        String policy = "{\"v\":1,\"retention\":{\"window\":\"7d\"}}";
        OAuth2AuthorizationRequest request = authorizationRequest(policy);

        assertThat(ConsentPageController.decodePolicy(request)).isEqualTo(policy);
    }

    @Test
    void decodePolicyReturnsNullWhenParameterMissingOrInvalid() {
        assertThat(ConsentPageController.decodePolicy(authorizationRequest(null))).isNull();
        OAuth2AuthorizationRequest invalid = OAuth2AuthorizationRequest.authorizationCode()
                .clientId("webui")
                .authorizationUri("http://127.0.0.1:8080/oauth2/authorize")
                .redirectUri("http://127.0.0.1:5173/oauth/callback")
                .scopes(Set.of("client:alice:read"))
                .state("state-1")
                .additionalParameters(Map.of("policy", "%%% not base64 %%%"))
                .build();
        assertThat(ConsentPageController.decodePolicy(invalid)).isNull();
    }

    private static OAuth2AuthorizationRequest authorizationRequest(String policyJson) {
        OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.authorizationCode()
                .clientId("webui")
                .authorizationUri("http://127.0.0.1:8080/oauth2/authorize")
                .redirectUri("http://127.0.0.1:5173/oauth/callback")
                .scopes(Set.of("client:alice:read"))
                .state("state-1");
        if (policyJson != null) {
            String encoded = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(policyJson.getBytes(StandardCharsets.UTF_8));
            builder.additionalParameters(Map.of(ConsentPageController.POLICY_PARAMETER, encoded));
        }
        return builder.build();
    }
}