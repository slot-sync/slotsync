package top.bcw2.slotsync.cp.account;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 账号表访问（控制面库）。
///
/// 只做行映射与 SQL；密码校验、事务边界在 {@link AccountService}。
@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    public UserRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserAccount> findByNormalizedEmail(String normalizedEmail) {
        List<UserAccount> rows = jdbc.query(
                "SELECT id, email, password_hash, created_at FROM app_user WHERE email_normalized = ?",
                (rs, rowNum) -> new UserAccount(
                        rs.getString("id"),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        timestampToInstant(rs.getTimestamp("created_at"))),
                normalizedEmail);
        return rows.stream().findFirst();
    }

    public Optional<UserAccount> findById(String id) {
        List<UserAccount> rows = jdbc.query(
                "SELECT id, email, password_hash, created_at FROM app_user WHERE id = ?",
                (rs, rowNum) -> new UserAccount(
                        rs.getString("id"),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        timestampToInstant(rs.getTimestamp("created_at"))),
                id);
        return rows.stream().findFirst();
    }

    public void insert(UserAccount account) {
        jdbc.update("INSERT INTO app_user (id, email, email_normalized, password_hash, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)",
                account.id(), account.email(), account.email().toLowerCase(java.util.Locale.ROOT),
                account.passwordHash(), Timestamp.from(account.createdAt()));
    }

    public void updatePassword(String id, String passwordHash) {
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE id = ?", passwordHash, id);
    }

    public void deleteById(String id) {
        jdbc.update("DELETE FROM app_user WHERE id = ?", id);
    }

    private static Instant timestampToInstant(Timestamp timestamp) {
        return timestamp == null ? Instant.EPOCH : timestamp.toInstant();
    }
}