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
    public List<TokenRow> listActive(String userId, Instant now) {
        List<TokenRow> rows = this.jdbc.query(
                "SELECT a.id, a.authorized_scopes, a.access_token_issued_at, a.access_token_expires_at, "
                        + "a.refresh_token_issued_at, a.refresh_token_expires_at, u.last_used_at "
                        + "FROM oauth2_authorization a "
                        + "LEFT JOIN token_usage u ON u.authorization_id = a.id "
                        + "WHERE a.principal_name = ?",
                (rs, rowNum) -> new TokenRow(
                        rs.getString("id"),
                        splitScopes(rs.getString("authorized_scopes")),
                        timestamp(rs.getTimestamp("access_token_issued_at")),
                        timestamp(rs.getTimestamp("access_token_expires_at")),
                        timestamp(rs.getTimestamp("refresh_token_issued_at")),
                        timestamp(rs.getTimestamp("refresh_token_expires_at")),
                        timestamp(rs.getTimestamp("last_used_at"))),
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
    public boolean delete(String userId, String id) {
        return this.jdbc.update("DELETE FROM oauth2_authorization WHERE principal_name = ? AND id = ?",
                userId, id) > 0;
    }

    /// 吊销该用户全部授权（改密/注销账号/删 cid 的级联动作）。
    public int deleteAll(String userId) {
        return this.jdbc.update("DELETE FROM oauth2_authorization WHERE principal_name = ?", userId);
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
    public record TokenRow(String id, List<String> scopes, Instant accessIssuedAt, Instant accessExpiresAt,
            Instant refreshIssuedAt, Instant refreshExpiresAt, Instant lastUsedAt) {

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