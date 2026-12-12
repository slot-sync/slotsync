package top.bcw2.slotsync.cp.account;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// account_token 表访问（控制面库）。
@Repository
public class AccountTokenRepository {

    private static final String SELECT_COLUMNS = "SELECT id, user_id, purpose, token_hash, new_email, "
            + "expires_at, consumed_at, created_at FROM account_token ";

    private final JdbcTemplate jdbc;

    public AccountTokenRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AccountToken token) {
        jdbc.update("INSERT INTO account_token (id, user_id, purpose, token_hash, new_email, expires_at, "
                        + "consumed_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                token.id(), token.userId(), token.purpose().name(), token.tokenHash(), token.newEmail(),
                Timestamp.from(token.expiresAt()),
                token.consumedAt() == null ? null : Timestamp.from(token.consumedAt()),
                Timestamp.from(token.createdAt()));
    }

    public Optional<AccountToken> findByHash(String tokenHash) {
        return jdbc.query(SELECT_COLUMNS + "WHERE token_hash = ?", (rs, rowNum) -> map(rs), tokenHash)
                .stream().findFirst();
    }

    /// 原子消费：只有未消费的行会被标记，返回 false 表示已被别人先用掉。
    public boolean consume(String id, Instant now) {
        return jdbc.update("UPDATE account_token SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL",
                Timestamp.from(now), id) == 1;
    }

    public int countIssuedSince(String userId, AccountTokenPurpose purpose, Instant since) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM account_token WHERE user_id = ? AND purpose = ? "
                + "AND created_at >= ?", Integer.class, userId, purpose.name(), Timestamp.from(since));
        return count == null ? 0 : count;
    }

    /// 重新签发前作废旧令牌：邮件的「最后收到的那封才有效」。
    public void invalidateOutstanding(String userId, AccountTokenPurpose purpose, Instant now) {
        jdbc.update("UPDATE account_token SET consumed_at = ? WHERE user_id = ? AND purpose = ? "
                + "AND consumed_at IS NULL", Timestamp.from(now), userId, purpose.name());
    }

    public void deleteAll(String userId) {
        jdbc.update("DELETE FROM account_token WHERE user_id = ?", userId);
    }

    public List<AccountToken> listByUser(String userId) {
        return jdbc.query(SELECT_COLUMNS + "WHERE user_id = ? ORDER BY created_at DESC",
                (rs, rowNum) -> map(rs), userId);
    }

    private static AccountToken map(ResultSet rs) throws SQLException {
        return new AccountToken(
                rs.getString("id"),
                rs.getString("user_id"),
                AccountTokenPurpose.valueOf(rs.getString("purpose")),
                rs.getString("token_hash"),
                rs.getString("new_email"),
                instant(rs.getTimestamp("expires_at")),
                instant(rs.getTimestamp("consumed_at")),
                instant(rs.getTimestamp("created_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}