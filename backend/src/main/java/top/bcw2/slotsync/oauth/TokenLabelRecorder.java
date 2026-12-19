package top.bcw2.slotsync.oauth;

import java.sql.Timestamp;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 记录一条授权记录的设备标识（`label`）。
///
/// 口径见 control-plane-v1.md：`label` 是「设备标识，可为 null」。它是展示字段，
/// 不参与鉴权；服务端不解析内容，只把 token 颁发那次请求的 User-Agent 规整后存下来。
///
/// 写入时机见 [LabelRecordingOAuth2AuthorizationService]：只在 token 端点的保存
/// （`POST /oauth2/token` 的授权码兑换或刷新）才有 access token，也只有那一刻的
/// 请求头代表「这台设备」。刷新时覆盖写 = 按 tag 的语义重新冻结。
///
/// 与 [TokenUsageRecorder] 同一模式：一条授权记录一份额外元数据，单独建表
/// （V10），不给 `oauth2_authorization` 加列。
@Component
public class TokenLabelRecorder {

    private final JdbcTemplate jdbc;

    public TokenLabelRecorder(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /// 冻结（或重新冻结）一条授权的 label；没有可用值时不写库。
    public void record(String authorizationId, String label, Instant frozenAt) {
        if (authorizationId == null || authorizationId.isBlank() || label == null) {
            return;
        }
        this.jdbc.update("INSERT INTO token_label (authorization_id, label, frozen_at) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE label = VALUES(label), frozen_at = VALUES(frozen_at)",
                authorizationId, label, Timestamp.from(frozenAt));
    }
}
