package top.bcw2.slotsync.oauth;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;

import top.bcw2.slotsync.it.TestDatabases;

import static org.assertj.core.api.Assertions.assertThat;

/// 动态注册 client 的落库/读取（`oauth_client`，V9）。
///
/// 真库：Flyway 迁移、空格分隔的列表列、scope 模板在 `ClientSettings` 里的往返。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcDynamicClientRepositoryIT {

    private TestDatabases db;

    private JdbcDynamicClientRepository repository;

    private OAuthProperties properties;

    @BeforeAll
    void setUpDatabase() {
        this.db = TestDatabases.create();
        this.db.migrateCp();
        this.properties = new OAuthProperties();
        this.repository = new JdbcDynamicClientRepository(this.db.cp(), this.properties);
    }

    @AfterAll
    void closeDatabase() {
        this.db.close();
    }

    @BeforeEach
    void clean() {
        this.db.cp().update("DELETE FROM oauth_client");
    }

    @Test
    void roundTripsADynamicallyRegisteredClient() {
        RegisteredClient client = client("cli-1", "client:*:read");

        this.repository.save(client);

        RegisteredClient found = this.repository.findByClientId("cli-1").orElseThrow();
        assertThat(found.getId()).isEqualTo(client.getId());
        assertThat(found.getClientName()).isEqualTo("SlotSync CLI");
        assertThat(found.getClientAuthenticationMethods()).containsExactly(ClientAuthenticationMethod.NONE);
        assertThat(found.getAuthorizationGrantTypes())
                .containsExactlyInAnyOrder(AuthorizationGrantType.AUTHORIZATION_CODE,
                        AuthorizationGrantType.REFRESH_TOKEN);
        assertThat(found.getRedirectUris()).containsExactly("http://127.0.0.1:53682/callback");
        assertThat(found.getClientSettings().isRequireProofKey()).isTrue();
        assertThat(found.getClientSettings().isRequireAuthorizationConsent()).isTrue();
        assertThat(ScopeTemplate.of(found).asString()).isEqualTo("client:*:read");
        assertThat(found.getTokenSettings().getAccessTokenTimeToLive()).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void findsTheSameClientById() {
        RegisteredClient client = client("cli-2", null);
        this.repository.save(client);

        assertThat(this.repository.findById(client.getId()).orElseThrow().getClientId()).isEqualTo("cli-2");
    }

    @Test
    void aClientWithoutAScopeTemplateReadsBackAsAnEmptyTemplate() {
        this.repository.save(client("cli-3", null));

        RegisteredClient found = this.repository.findByClientId("cli-3").orElseThrow();
        // 空模板不是「没有模板」：动态 client 读回后必须 fail closed，一个 cid 权限点都不许
        assertThat(ScopeTemplate.of(found)).isSameAs(ScopeTemplate.NONE);
        assertThat(ScopeTemplate.of(found).allows("client:alpha:read")).isFalse();
    }

    @Test
    void savingTheSameIdTwiceUpdatesTheRowInsteadOfFailing() {
        RegisteredClient client = client("cli-4", null);
        this.repository.save(client);
        this.repository.save(RegisteredClient.from(client).clientName("renamed").build());

        assertThat(this.repository.findByClientId("cli-4").orElseThrow().getClientName()).isEqualTo("renamed");
    }

    @Test
    void unknownClientIdsAreEmpty() {
        assertThat(this.repository.findByClientId("missing")).isEmpty();
        assertThat(this.repository.findById("missing")).isEmpty();
    }

    private RegisteredClient client(String clientId, String scopeTemplate) {
        ClientSettings.Builder clientSettings = ClientSettings.builder()
                .requireProofKey(true)
                .requireAuthorizationConsent(true);
        if (scopeTemplate != null) {
            clientSettings.setting(ScopeTemplate.SETTING_KEY, scopeTemplate);
        }
        return RegisteredClient.withId(UUID.randomUUID().toString())
                .clientId(clientId)
                .clientIdIssuedAt(Instant.parse("2026-12-12T00:00:00Z"))
                .clientName("SlotSync CLI")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri("http://127.0.0.1:53682/callback")
                .clientSettings(clientSettings.build())
                .tokenSettings(OAuthClientDefaults.tokenSettings(this.properties))
                .build();
    }
}
