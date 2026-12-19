package top.bcw2.slotsync.oauth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;

import static org.assertj.core.api.Assertions.assertThat;

/// 静态（yaml）与动态（`oauth_client` 表）两种 client 的合成视图。
///
/// SAS 的所有调用点只认一个 `RegisteredClientRepository`：动态注册出来的 client 必须
/// 和配置里的 client 一样查得到，配置里的 client 也不能被同名动态 client 顶掉。
class CompositeRegisteredClientRepositoryTest {

    private final FakeDynamicClients dynamic = new FakeDynamicClients();

    private final CompositeRegisteredClientRepository repository = new CompositeRegisteredClientRepository(
            new InMemoryRegisteredClientRepository(
                    staticClient("webui"), staticClient("probe-client")),
            this.dynamic);

    @Test
    void findsAStaticClientByClientIdAndById() {
        assertThat(this.repository.findByClientId("webui")).isNotNull();
        assertThat(this.repository.findById("webui")).isNotNull();
    }

    @Test
    void findsADynamicClientWhenNoStaticClientMatches() {
        RegisteredClient client = staticClient("cli");
        this.dynamic.save(client);

        assertThat(this.repository.findByClientId("cli")).isSameAs(client);
        assertThat(this.repository.findById(client.getId())).isSameAs(client);
    }

    @Test
    void theStaticConfigurationWinsWhenBothDeclareTheSameClientId() {
        this.dynamic.save(staticClient("webui"));

        RegisteredClient found = this.repository.findByClientId("webui");
        assertThat(found.getClientId()).isEqualTo("webui");
        assertThat(this.repository.findById("webui")).isNotNull();
    }

    @Test
    void saveGoesToTheDynamicStore() {
        RegisteredClient client = staticClient("cli");

        this.repository.save(client);

        assertThat(this.dynamic.clients).containsKey("cli");
    }

    @Test
    void unknownClientsAreNull() {
        assertThat(this.repository.findByClientId("missing")).isNull();
        assertThat(this.repository.findById("missing")).isNull();
    }

    private static RegisteredClient staticClient(String clientId) {
        return RegisteredClient.withId(clientId)
                .clientId(clientId)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://127.0.0.1:5173/oauth/callback")
                .build();
    }

    private static final class FakeDynamicClients implements DynamicClientRepository {

        private final Map<String, RegisteredClient> clients = new LinkedHashMap<>();

        @Override
        public void save(RegisteredClient registeredClient) {
            this.clients.put(registeredClient.getClientId(), registeredClient);
        }

        @Override
        public Optional<RegisteredClient> findByClientId(String clientId) {
            return Optional.ofNullable(this.clients.get(clientId));
        }

        @Override
        public Optional<RegisteredClient> findById(String id) {
            return this.clients.values().stream().filter(client -> client.getId().equals(id)).findFirst();
        }
    }
}
