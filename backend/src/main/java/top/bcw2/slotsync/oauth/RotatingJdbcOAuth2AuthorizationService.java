package top.bcw2.slotsync.oauth;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.util.StringUtils;

/// refresh token 轮换 + 重放检测。
///
/// 轮换由 `TokenSettings.reuseRefreshTokens(false)` 打开：每次刷新都发新的 refresh
/// token，旧值从 `oauth2_authorization.refresh_token_value` 上消失。旧值不丢，
/// 而是写进 `oauth2_refresh_rotation`——**它存在的唯一目的**就是：有人拿旧值来换时
/// 能认出来，并把整条 grant（authorization 行连同 access token）删掉。
///
/// 为什么删除整条 grant 而不是只拒绝这一次：旧 refresh token 只可能来自泄漏（合法
/// 客户端刷新后拿到的是新值）。此时同时有两个持有者，继续信任其中任何一个都是错的。
///
/// access token 的哈希存储仍由父类负责，这里只加轮换列。
public class RotatingJdbcOAuth2AuthorizationService extends HashedJdbcOAuth2AuthorizationService {

    /// 读取保存前的 refresh token 值：与保存后的值比较即可判断「刚刚发生了一次轮换」。
    static final String SELECT_REFRESH_TOKEN_VALUE =
            "SELECT refresh_token_value FROM oauth2_authorization WHERE id = ?";

    /// 记录被换掉的旧值。同一条旧值重复写入是幂等的（`token_hash` 是主键）。
    static final String RECORD_ROTATION =
            "INSERT INTO oauth2_refresh_rotation (token_hash, authorization_id, rotated_at) "
                    + "VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE rotated_at = VALUES(rotated_at)";

    static final String FIND_ROTATED = "SELECT authorization_id FROM oauth2_refresh_rotation WHERE token_hash = ?";

    static final String DELETE_AUTHORIZATION = "DELETE FROM oauth2_authorization WHERE id = ?";

    static final String DELETE_ROTATIONS = "DELETE FROM oauth2_refresh_rotation WHERE authorization_id = ?";

    private final JdbcOperations jdbc;

    public RotatingJdbcOAuth2AuthorizationService(JdbcOperations jdbcOperations,
            RegisteredClientRepository registeredClientRepository) {
        super(jdbcOperations, registeredClientRepository);
        this.jdbc = jdbcOperations;
    }

    @Override
    public void save(OAuth2Authorization authorization) {
        String previousRefreshToken = this.jdbc.query(SELECT_REFRESH_TOKEN_VALUE, (rs, rowNum) -> rs.getString(1),
                authorization.getId()).stream().filter(Objects::nonNull).findFirst().orElse(null);
        super.save(authorization);
        String currentRefreshToken = refreshTokenValue(authorization);
        if (StringUtils.hasText(previousRefreshToken) && !previousRefreshToken.equals(currentRefreshToken)) {
            this.jdbc.update(RECORD_ROTATION, HashedJdbcOAuth2AuthorizationService.hash(previousRefreshToken),
                    authorization.getId(), java.sql.Timestamp.from(Instant.now()));
        }
    }

    @Override
    public OAuth2Authorization findByToken(String token, OAuth2TokenType tokenType) {
        OAuth2Authorization authorization = super.findByToken(token, tokenType);
        if (authorization != null) {
            return authorization;
        }
        if (!StringUtils.hasText(token)) {
            return null;
        }
        if (tokenType != null && !OAuth2TokenType.REFRESH_TOKEN.equals(tokenType)) {
            return null;
        }
        List<String> authorizationIds = new ArrayList<>(this.jdbc.queryForList(FIND_ROTATED, String.class,
                HashedJdbcOAuth2AuthorizationService.hash(token)));
        for (String authorizationId : authorizationIds) {
            this.jdbc.update(DELETE_AUTHORIZATION, authorizationId);
            this.jdbc.update(DELETE_ROTATIONS, authorizationId);
        }
        return null;
    }

    private static String refreshTokenValue(OAuth2Authorization authorization) {
        OAuth2Authorization.Token<OAuth2RefreshToken> refreshToken = authorization.getRefreshToken();
        return refreshToken == null ? null : refreshToken.getToken().getTokenValue();
    }
}