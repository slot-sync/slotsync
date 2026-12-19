package top.bcw2.slotsync.cp.token;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// OAuth2 授权记录（token 生命周期）的控制面读取与吊销。
///
/// SAS 把 authorization code / access token / refresh token 存在同一行
/// `oauth2_authorization`：吊销一行即同时作废这三种凭据。
/// 不读 token 明文列（access token 已哈希，refresh 明文只供框架回查）。
///
/// 本类同时负责 SAS 的授权确认表 `oauth2_authorization_consent` 与本项目的
/// `token_usage`（token 最后使用时间）、`token_label`（设备标识）的级联清理。
@Repository
public class TokenRepository {

    private final JdbcTemplate jdbc;

    public TokenRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /// 该用户当前仍可用的授权（refresh 未过期，或没有 refresh 时 access 未过期）。
    ///
    /// `last_used_at` 来自 `token_usage`（access token 最后一次被 introspect 成功的时间，
    /// 由 `oauth/TokenUsageRecorder` 写入）：从未用过则为 null。
    /// 不用签发时间冒充——签发时间等于创建时间，对「这个 token 还在用吗」没有信息量。
    ///
    /// `label` 来自 `token_label`（token 颁发/刷新时的设备标识，由
    /// `oauth/LabelRecordingOAuth2AuthorizationService` 写入）：客户端没带设备标识时为 null。
    public List<TokenRow> listActive(String userId, Instant now) {
        List<TokenRow> rows = this.jdbc.query(
                "SELECT a.id, a.authorized_scopes, a.access_token_issued_at, a.access_token_expires_at, "
                        + "a.refresh_token_issued_at, a.refresh_token_expires_at, u.last_used_at, l.label "
                        + "FROM oauth2_authorization a "
                        + "LEFT JOIN token_usage u ON u.authorization_id = a.id "
                        + "LEFT JOIN token_label l ON l.authorization_id = a.id "
                        + "WHERE a.principal_name = ?",
                (rs, rowNum) -> new TokenRow(
                        rs.getString("id"),
                        splitScopes(rs.getString("authorized_scopes")),
                        timestamp(rs.getTimestamp("access_token_issued_at")),
                        timestamp(rs.getTimestamp("access_token_expires_at")),
                        timestamp(rs.getTimestamp("refresh_token_issued_at")),
                        timestamp(rs.getTimestamp("refresh_token_expires_at")),
                        timestamp(rs.getTimestamp("last_used_at")),
                        rs.getString("label")),
                userId);
        List<TokenRow> active = new ArrayList<>();
        for (TokenRow row : rows) {
            if (row.isActive(now)) {
                active.add(row);
            }
        }
        active.sort(Comparator.comparing(TokenRow::createdAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(TokenRow::id));
        return active;
    }

    /// 吊销单条授权；不存在或不属于该用户 → false。
    ///
    /// 连带删掉该授权的 `token_usage` / `token_label` 行：没有授权就没有「最后一次使用」
    /// 和「设备标识」。
    public boolean delete(String userId, String id) {
        this.jdbc.update("DELETE FROM token_usage WHERE authorization_id = ?", id);
        this.jdbc.update("DELETE FROM token_label WHERE authorization_id = ?", id);
        return this.jdbc.update("DELETE FROM oauth2_authorization WHERE principal_name = ? AND id = ?",
                userId, id) > 0;
    }

    /// 吊销该用户全部授权（改密/注销账号/删 cid 的级联动作）。
    public int deleteAll(String userId) {
        this.jdbc.update("DELETE FROM token_usage WHERE authorization_id IN "
                + "(SELECT id FROM oauth2_authorization WHERE principal_name = ?)", userId);
        this.jdbc.update("DELETE FROM token_label WHERE authorization_id IN "
                + "(SELECT id FROM oauth2_authorization WHERE principal_name = ?)", userId);
        return this.jdbc.update("DELETE FROM oauth2_authorization WHERE principal_name = ?", userId);
    }

    /// 删掉该用户的全部授权确认记录（注销账号的级联动作）。
    ///
    /// 确认记录按 (registered_client_id, principal_name) 存；账号注销后这些行既没人能读，
    /// 也没有任何东西会来清理它们。
    public int deleteConsents(String userId) {
        return this.jdbc.update("DELETE FROM oauth2_authorization_consent WHERE principal_name = ?", userId);
    }

    private static List<String> splitScopes(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return List.of();
        }
        return List.of(scopes.trim().split("\\s+"));
    }

    private static Instant timestamp(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    /// `oauth2_authorization` 一行的可展示视图。
    ///
    /// `label` 是 device identifier（可为 null）：注册/授权流程不产生它，只有 token
    /// 颁发那一次请求带了 User-Agent 才会有值。
    public record TokenRow(String id, List<String> scopes, Instant accessIssuedAt, Instant accessExpiresAt,
            Instant refreshIssuedAt, Instant refreshExpiresAt, Instant lastUsedAt, String label) {

        public Instant createdAt() {
            Instant earliest = null;
            for (Instant candidate : new Instant[] { accessIssuedAt, refreshIssuedAt }) {
                if (candidate != null && (earliest == null || candidate.isBefore(earliest))) {
                    earliest = candidate;
                }
            }
            return earliest;
        }

        boolean isActive(Instant now) {
            if (refreshExpiresAt != null) {
                return refreshExpiresAt.isAfter(now);
            }
            return accessExpiresAt != null && accessExpiresAt.isAfter(now);
        }
    }
}