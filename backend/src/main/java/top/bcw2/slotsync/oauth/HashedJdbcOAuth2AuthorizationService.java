package top.bcw2.slotsync.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.util.StringUtils;

/// access token opaque + 服务端存哈希，refresh token 保持原值（因为 p1 刷新不轮换，
/// 框架要用原值回查 authorization）。
///
/// 为什么只哈希 access token：SAS 的 introspection / 资源服务器 / 吊销都通过
/// `findByToken(raw, ...)` 反查；refresh token 由框架在刷新时原值复用，哈希会让
/// `OAuth2Authorization.getToken(raw)` 失配（p1 不做轮换，故 refresh 不能哈希）。
///
/// 哈希口径：`SHA-256(token)` 的 64 位小写十六进制串，写入既有 `access_token_value`
/// 列（不新增列，SAS 迁移无需改动）。`save()` 时替换为哈希；`findByToken()` 先走
/// 框架默认查询（授权码/state/refresh 原值命中），未命中再按哈希列反查并重建带明文的
/// authorization 返回——调用方（吊销/刷新）拿到的 token 值仍是明文字符串。
///
/// 列类型：`access_token_value` 是 `varchar(64)`（V5 迁移从 blob 改过来），
/// 配套索引让哈希反查走索引；SAS 启动时按实际列类型绑定/读取参数，String 列对它透明。
///
/// 注意：幂等性依赖「明文 token 不可能是 64 位 hex 串」（SAS opaque 生成器给 UUID），
/// 因此重复保存已哈希值不会二次哈希。
public class HashedJdbcOAuth2AuthorizationService extends JdbcOAuth2AuthorizationService {

    private static final Pattern HASHED_VALUE = Pattern.compile("[0-9a-f]{64}");

    /// 按哈希反查 access token 的 id。
    ///
    /// 列是 `varchar(64)` 且有索引（V5__token_lookup_indexes.sql 把原来的 blob 改成了
    /// 定长 varchar），等值比较直接走索引。**不要写 `CAST(access_token_value AS CHAR)`**：
    /// CAST 让索引失效，又回到全表扫描——数据面每个请求都要 introspect 一次。
    static final String SELECT_ID_BY_ACCESS_TOKEN_HASH =
            "SELECT id FROM oauth2_authorization WHERE access_token_value = ?";

    private final JdbcOperations jdbcOperations;

    public HashedJdbcOAuth2AuthorizationService(JdbcOperations jdbcOperations,
            RegisteredClientRepository registeredClientRepository) {
        super(jdbcOperations, registeredClientRepository);
        this.jdbcOperations = jdbcOperations;
    }

    @Override
    public void save(OAuth2Authorization authorization) {
        super.save(withHashedAccessToken(authorization));
    }

    @Override
    public OAuth2Authorization findByToken(String token, OAuth2TokenType tokenType) {
        OAuth2Authorization authorization = super.findByToken(token, tokenType);
        if (authorization != null) {
            return authorization;
        }
        if (!StringUtils.hasText(token) || !isAccessTokenLookup(tokenType)) {
            return null;
        }
        List<String> ids = this.jdbcOperations.queryForList(SELECT_ID_BY_ACCESS_TOKEN_HASH,
                String.class, hash(token));
        for (String id : ids) {
            OAuth2Authorization stored = findById(id);
            if (stored == null || stored.getAccessToken() == null) {
                continue;
            }
            OAuth2AccessToken storedToken = stored.getAccessToken().getToken();
            OAuth2AccessToken rawToken = new OAuth2AccessToken(storedToken.getTokenType(), token,
                    storedToken.getIssuedAt(), storedToken.getExpiresAt(), storedToken.getScopes());
            return OAuth2Authorization.from(stored).token(rawToken).build();
        }
        return null;
    }

    static String hash(String tokenValue) {
        return HexFormat.of().formatHex(hashBytes(tokenValue));
    }

    static byte[] hashBytes(String tokenValue) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(tokenValue.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    static boolean isHashed(String tokenValue) {
        return tokenValue != null && HASHED_VALUE.matcher(tokenValue).matches();
    }

    private static boolean isAccessTokenLookup(OAuth2TokenType tokenType) {
        return tokenType == null || OAuth2TokenType.ACCESS_TOKEN.equals(tokenType);
    }

    private static OAuth2Authorization withHashedAccessToken(OAuth2Authorization authorization) {
        OAuth2Authorization.Token<OAuth2AccessToken> accessToken = authorization.getAccessToken();
        if (accessToken == null) {
            return authorization;
        }
        OAuth2AccessToken raw = accessToken.getToken();
        if (isHashed(raw.getTokenValue())) {
            return authorization;
        }
        OAuth2AccessToken hashed = new OAuth2AccessToken(raw.getTokenType(), hash(raw.getTokenValue()),
                raw.getIssuedAt(), raw.getExpiresAt(), raw.getScopes());
        // token(T) 会复制同类 token 的 metadata（如 invalidated），吊销/失效标记不丢。
        return OAuth2Authorization.from(authorization).token(hashed).build();
    }
}