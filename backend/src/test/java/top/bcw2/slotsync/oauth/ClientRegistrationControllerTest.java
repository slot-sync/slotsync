package top.bcw2.slotsync.oauth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/// 端点层：201 + RFC 7591 §3.2.1 响应体、错误按 §3.2.2 输出。
///
/// 只起 controller（standalone），安全链与 JSON 序列化的完整行为由集成测试覆盖：
/// 这里要证明的是状态码、字段名（snake_case）与错误体形状没写错。
class ClientRegistrationControllerTest {

    private final ClientRegistrationService service = new ClientRegistrationService(
            new FakeClients(), new OAuthProperties(), new ClientRegistrationProperties(),
            new RegistrationRateLimiter(10));

    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new ClientRegistrationController(this.service))
            .build();

    @Test
    void respondsWithCreatedAndRegistrationDocument() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"redirect_uris":["http://127.0.0.1:47291/callback"],
                         "client_name":"Slotsync CLI",
                         "scope":"client:*:read"}"""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.client_id").isNotEmpty())
                .andExpect(jsonPath("$.client_id_issued_at").isNumber())
                .andExpect(jsonPath("$.redirect_uris[0]").value("http://127.0.0.1:47291/callback"))
                .andExpect(jsonPath("$.grant_types[0]").value("authorization_code"))
                .andExpect(jsonPath("$.response_types[0]").value("code"))
                .andExpect(jsonPath("$.token_endpoint_auth_method").value("none"))
                .andExpect(jsonPath("$.client_name").value("Slotsync CLI"))
                .andExpect(jsonPath("$.scope").value("client:*:read"))
                .andExpect(jsonPath("$.client_secret").doesNotExist());
    }

    @Test
    void omitsOptionalScopeWhenNotRegistered() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"http://127.0.0.1:47291/callback\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scope").doesNotExist());
    }

    @Test
    void mapsRedirectUriFailureToProtocolErrorBody() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"http://app.example.com/cb\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_redirect_uri"))
                .andExpect(jsonPath("$.error_description").isNotEmpty())
                .andExpect(jsonPath("$.message").doesNotExist());
    }

    @Test
    void mapsMetadataFailureToProtocolErrorBody() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\":[\"http://127.0.0.1/cb\"],\"token_endpoint_auth_method\":\"client_secret_basic\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_client_metadata"));
    }

    @Test
    void mapsMalformedBodyToInvalidClientMetadata() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"redirect_uris\": \"not-a-list\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_client_metadata"));
    }

    @Test
    void rejectsNonJsonContentType() throws Exception {
        this.mvc.perform(post(ClientRegistrationController.ENDPOINT)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("redirect_uris=http%3A%2F%2F127.0.0.1%3A47291%2Fcallback"))
                .andExpect(status().isUnsupportedMediaType());
    }

    private static final class FakeClients implements DynamicClientRepository {

        private final Map<String, RegisteredClient> byId = new LinkedHashMap<>();

        @Override
        public void save(RegisteredClient registeredClient) {
            this.byId.put(registeredClient.getId(), registeredClient);
        }

        @Override
        public Optional<RegisteredClient> findByClientId(String clientId) {
            return this.byId.values().stream()
                    .filter(client -> client.getClientId().equals(clientId))
                    .findFirst();
        }

        @Override
        public Optional<RegisteredClient> findById(String id) {
            return Optional.ofNullable(this.byId.get(id));
        }
    }
}
