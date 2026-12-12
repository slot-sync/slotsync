package top.bcw2.slotsync.oauth;

import java.time.Instant;

import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2TokenType;

/// 包一层 [OAuth2AuthorizationService]，在 token 端点发 token 时顺手冻结设备标识（`label`）。
///
/// 为什么是装饰器而不是过滤器：`POST /oauth2/token` 是 SAS 自己的 filter，兑换授权码 /
/// 刷新 token 的落库发生在 provider 内部（`OAuth2AuthorizationCodeAuthenticationProvider`、
/// `OAuth2RefreshTokenAuthenticationProvider` 都调用 `authorizationService.save(...)`）。
/// 在 service 这一层才有「这次保存是不是刚发了 access token」的确切信号，也不需要
/// 解析表单参数或猜测请求路径。
///
/// 判据：`authorization.getAccessToken() != null`。授权请求（`/oauth2/authorize` 把
/// 未完成的请求存起来）和确认页保存时都没有 access token，因此天然不会被误记。
///
/// 刷新走同一条路径、同一个 authorization id，于是 UPSERT 覆盖 = 按 tag 语义
/// 「刷新时重新冻结」。读侧在 `cp/token/TokenRepository.listActive` 里联表读出。
public class LabelRecordingOAuth2AuthorizationService implements OAuth2AuthorizationService {

    private final OAuth2AuthorizationService delegate;
    private final TokenLabelRecorder labels;

    public LabelRecordingOAuth2AuthorizationService(OAuth2AuthorizationService delegate, TokenLabelRecorder labels) {
        this.delegate = delegate;
        this.labels = labels;
    }

    @Override
    public void save(OAuth2Authorization authorization) {
        this.delegate.save(authorization);
        if (authorization == null || authorization.getAccessToken() == null) {
            return;
        }
        String label = DeviceLabel.currentRequest();
        if (label != null) {
            this.labels.record(authorization.getId(), label, Instant.now());
        }
    }

    @Override
    public void remove(OAuth2Authorization authorization) {
        this.delegate.remove(authorization);
    }

    @Override
    public OAuth2Authorization findById(String id) {
        return this.delegate.findById(id);
    }

    @Override
    public OAuth2Authorization findByToken(String token, OAuth2TokenType tokenType) {
        return this.delegate.findByToken(token, tokenType);
    }
}
