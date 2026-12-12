package top.bcw2.slotsync.cp.account;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/// 账号表访问（控制面库）。
///
/// 只做行映射与 SQL；密码校验、事务边界在 {@link AccountService}。
@Repository
public class UserRepository {

    private static final String SELECT_COLUMNS =
            "SELECT id, email, password_hash, created_at, email_verified, email_verified_at, "
                    + "totp_secret, totp_activated_at FROM app_user ";

    private static final RowMapper<UserAccount> ROW_MAPPER = (rs, rowNum) -> new UserAccount(
            rs.getString("id"),
            rs.getString("email"),
            rs.getString("password_hash"),
            timestampToInstant(rs.getTimestamp("created_at")),
            rs.getBoolean("email_verified"),
            timestampToInstant(rs.getTimestamp("email_verified_at")),
            new UserAccount.TotpState(rs.getString("totp_secret"),
                    timestampToInstant(rs.getTimestamp("totp_activated_at"))));

    private final JdbcTemplate jdbc;

    public UserRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserAccount> findByNormalizedEmail(String normalizedEmail) {
        return jdbc.query(SELECT_COLUMNS + "WHERE email_normalized = ?", ROW_MAPPER, normalizedEmail)
                .stream().findFirst();
    }

    public Optional<UserAccount> findById(String id) {
        return jdbc.query(SELECT_COLUMNS + "WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    /// 验证门只关心这一个布尔值，不把整行读出来。
    public Optional<Boolean> findEmailVerified(String id) {
        return jdbc.query("SELECT email_verified FROM app_user WHERE id = ?",
                (rs, rowNum) -> rs.getBoolean(1), id).stream().findFirst();
    }

    public void insert(UserAccount account) {
        jdbc.update("INSERT INTO app_user (id, email, email_normalized, password_hash, created_at, "
                        + "email_verified, email_verified_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                account.id(), account.email(), account.email().toLowerCase(Locale.ROOT),
                account.passwordHash(), Timestamp.from(account.createdAt()),
                account.emailVerified(),
                account.emailVerifiedAt() == null ? null : Timestamp.from(account.emailVerifiedAt()));
    }

    public void updatePassword(String id, String passwordHash) {
        jdbc.update("UPDATE app_user SET password_hash = ? WHERE id = ?", passwordHash, id);
    }

    /// 邮箱变更落库：地址与归一化列必须一起改，否则下次登录查的是旧键。
    public void updateEmail(String id, String email) {
        jdbc.update("UPDATE app_user SET email = ?, email_normalized = ? WHERE id = ?",
                email, email.toLowerCase(Locale.ROOT), id);
    }

    public void markEmailVerified(String id, Instant at) {
        jdbc.update("UPDATE app_user SET email_verified = true, email_verified_at = ? WHERE id = ?",
                Timestamp.from(at), id);
    }

    public void updateTotp(String id, String secret, Instant activatedAt) {
        jdbc.update("UPDATE app_user SET totp_secret = ?, totp_activated_at = ? WHERE id = ?",
                secret, activatedAt == null ? null : Timestamp.from(activatedAt), id);
    }

    public void deleteById(String id) {
        jdbc.update("DELETE FROM app_user WHERE id = ?", id);
    }

    private static Instant timestampToInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /// 供测试与状态读取：全表 id（用于确认没有误伤旧账号）。
    public List<String> listIds() {
        return jdbc.queryForList("SELECT id FROM app_user", String.class);
    }
}