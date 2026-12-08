package top.bcw2.slotsync.oauth;

import java.time.Clock;
import java.time.Instant;
import java.util.Base64;

import org.springframework.security.crypto.keygen.Base64StringKeyGenerator;
import org.springframework.security.crypto.keygen.StringKeyGenerator;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenContext;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;

/// 给 public client（PKCE、无 secret）发 refresh token。
///
/// SAS 7.2 的 `OAuth2RefreshTokenGenerator` 会对 `NONE` 认证方式的授权码流程返回
/// null（"Do not issue refresh token to public client"）。本项目的 SDK / WebUI 都是
/// public client，且 p1 需要 30d refresh token，因此用自己的生成器：
/// 随机 opaque 串 + `refresh-token-ttl` 过期时间。refresh token 明文存库（p1 不轮换、
/// 只按原值查吊销），access token 才存哈希。
public final class PublicClientRefreshTokenGenerator implements OAuth2TokenGenerator<OAuth2RefreshToken> {

    private final StringKeyGenerator keyGenerator =
            new Base64StringKeyGenerator(Base64.getUrlEncoder().withoutPadding(), 96);

    private Clock clock = Clock.systemUTC();

    @Override
    public OAuth2RefreshToken generate(OAuth2TokenContext context) {
        if (!OAuth2TokenType.REFRESH_TOKEN.equals(context.getTokenType())) {
            return null;
        }
        Instant issuedAt = this.clock.instant();
        Instant expiresAt = issuedAt.plus(context.getRegisteredClient().getTokenSettings().getRefreshTokenTimeToLive());
        return new OAuth2RefreshToken(this.keyGenerator.generateKey(), issuedAt, expiresAt);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }
}