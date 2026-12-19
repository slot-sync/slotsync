package top.bcw2.slotsync.oauth;

import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;

/// 本项目所有 `RegisteredClient` 共用的 token 策略。
///
/// 静态 yaml client 与动态注册 client 必须是同一套口径，否则同一个授权流程会因为
/// client 来源不同而拿到不同有效期的 token。集中在这里，改策略只改一处。
final class OAuthClientDefaults {

    private OAuthClientDefaults() {
    }

    /// opaque access token（资源服务器靠 introspect 反查，见 `HashedTokenIntrospector`）、
    /// TTL 取 `slotsync.oauth.*`、每次刷新轮换 refresh token（见
    /// {@link RotatingJdbcOAuth2AuthorizationService}）。
    static TokenSettings tokenSettings(OAuthProperties properties) {
        return TokenSettings.builder()
                .accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                .accessTokenTimeToLive(properties.getAccessTokenTtl())
                .refreshTokenTimeToLive(properties.getRefreshTokenTtl())
                .authorizationCodeTimeToLive(properties.getAuthorizationCodeTtl())
                .reuseRefreshTokens(false)
                .build();
    }
}
