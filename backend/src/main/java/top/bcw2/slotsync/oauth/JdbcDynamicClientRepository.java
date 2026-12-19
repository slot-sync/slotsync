package top.bcw2.slotsync.oauth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

/// `oauth_client` 表的读写：把动态注册的 client 存成行，再还原成 SAS 的
/// {@link RegisteredClient}。
///
/// 只存本项目真正用到的字段：public client（`NONE` 认证、无 secret）、grant 类型、
/// 回调地址、scope 模板、PKCE/确认页开关。token 策略不落库——它来自配置
/// （{@link OAuthClientDefaults}），和 yaml 静态 client 同源，改配置对两类 client 同时生效。
@Repository
public class JdbcDynamicClientRepository implements DynamicClientRepository {

    static final String SAVE = "INSERT INTO oauth_client (id, client_id, client_id_issued_at, client_name, "
            + "redirect_uris, authorization_grant_types, scope_template, require_proof_key, "
            + "require_authorization_consent, registered_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON DUPLICATE KEY UPDATE client_name = VALUES(client_name), redirect_uris = VALUES(redirect_uris), "
            + "authorization_grant_types = VALUES(authorization_grant_types), "
            + "scope_template = VALUES(scope_template), require_proof_key = VALUES(require_proof_key), "
            + "require_authorization_consent = VALUES(require_authorization_consent)";

    static final String SELECT = "SELECT id, client_id, client_id_issued_at, client_name, redirect_uris, "
            + "authorization_grant_types, scope_template, require_proof_key, require_authorization_consent "
            + "FROM oauth_client ";

    private final JdbcTemplate jdbc;

    private final OAuthProperties properties;

    public JdbcDynamicClientRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc, OAuthProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Override
    public void save(RegisteredClient registeredClient) {
        ScopeTemplate template = ScopeTemplate.of(registeredClient);
        this.jdbc.update(SAVE,
                registeredClient.getId(),
                registeredClient.getClientId(),
                Timestamp.from(registeredClient.getClientIdIssuedAt() == null
                        ? Instant.now() : registeredClient.getClientIdIssuedAt()),
                registeredClient.getClientName() == null ? registeredClient.getClientId()
                        : registeredClient.getClientName(),
                join(registeredClient.getRedirectUris()),
                join(registeredClient.getAuthorizationGrantTypes().stream()
                        .map(AuthorizationGrantType::getValue).toList()),
                template == null ? "" : template.asString(),
                registeredClient.getClientSettings().isRequireProofKey(),
                registeredClient.getClientSettings().isRequireAuthorizationConsent(),
                Timestamp.from(Instant.now()));
    }

    @Override
    public Optional<RegisteredClient> findByClientId(String clientId) {
        return this.jdbc.query(SELECT + "WHERE client_id = ?", this::mapRow, clientId).stream().findFirst();
    }

    @Override
    public Optional<RegisteredClient> findById(String id) {
        return this.jdbc.query(SELECT + "WHERE id = ?", this::mapRow, id).stream().findFirst();
    }

    private RegisteredClient mapRow(ResultSet rs, int rowNum) throws SQLException {
        ClientSettings.Builder clientSettings = ClientSettings.builder()
                .requireProofKey(rs.getBoolean("require_proof_key"))
                .requireAuthorizationConsent(rs.getBoolean("require_authorization_consent"));
        String template = rs.getString("scope_template");
        // 空串也要写进 setting：动态 client 的「没有模板」是明确登记的空模板（fail closed），
        // 与 yaml 静态 client（没有这个 key、不受模板约束）区分开。
        clientSettings.setting(ScopeTemplate.SETTING_KEY, template == null ? "" : template);
        RegisteredClient.Builder builder = RegisteredClient.withId(rs.getString("id"))
                .clientId(rs.getString("client_id"))
                .clientIdIssuedAt(instant(rs.getTimestamp("client_id_issued_at")))
                .clientName(rs.getString("client_name"))
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .clientSettings(clientSettings.build())
                .tokenSettings(OAuthClientDefaults.tokenSettings(this.properties));
        for (String grantType : split(rs.getString("authorization_grant_types"))) {
            builder.authorizationGrantType(new AuthorizationGrantType(grantType));
        }
        for (String redirectUri : split(rs.getString("redirect_uris"))) {
            builder.redirectUri(redirectUri);
        }
        return builder.build();
    }

    private static String join(Iterable<String> values) {
        return String.join(" ", values);
    }

    private static List<String> split(String value) {
        if (!StringUtils.hasText(value)) {
            return List.of();
        }
        return Arrays.stream(value.trim().split("\\s+")).toList();
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
