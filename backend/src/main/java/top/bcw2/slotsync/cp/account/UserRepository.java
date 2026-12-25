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
                    + "totp_secret, totp_activated_at, is_admin FROM app_user ";

    private static final RowMapper<UserAccount> ROW_MAPPER = (rs, rowNum) -> new UserAccount(
            rs.getString("id"),
            rs.getString("email"),
            rs.getString("password_hash"),
            timestampToInstant(rs.getTimestamp("created_at")),
            rs.getBoolean("email_verified"),
            timestampToInstant(rs.getTimestamp("email_verified_at")),
            new UserAccount.TotpState(rs.getString("totp_secret"),
                    timestampToInstant(rs.getTimestamp("totp_activated_at"))),
            rs.getBoolean("is_admin"));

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
                        + "email_verified, email_verified_at, is_admin) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                account.id(), account.email(), account.email().toLowerCase(Locale.ROOT),
                account.passwordHash(), Timestamp.from(account.createdAt()),
                account.emailVerified(),
                account.emailVerifiedAt() == null ? null : Timestamp.from(account.emailVerifiedAt()),
                account.isAdmin());
    }

    /// 认领「实例首位管理员」：instance_state 的单例行不存在时插入成功（返回 1）。
    ///
    /// 并发注册由主键冲突串行化：后到的事务会等先到的事务提交，然后返回 0。
    /// 必须与账号插入处于同一个控制面事务里——插入失败（如邮箱重复）时认领一并回滚。
    ///
    /// 用 `INSERT IGNORE` 而不是 `ON DUPLICATE KEY UPDATE id = id`：连接默认带
    /// CLIENT_FOUND_ROWS 时后者对「重复且不改值」也返回 1，会把每一位新用户都当成首位管理员。
    public int claimFirstRegistration() {
        return jdbc.update("INSERT IGNORE INTO instance_state (id) VALUES (1)");
    }

    public void recordFirstAdmin(String userId) {
        jdbc.update("UPDATE instance_state SET first_admin_user_id = ? WHERE id = 1", userId);
    }

    /// 锁住全部管理员行并返回其 id（调用方必须在控制面事务内使用）。
    /// 用于「不能删掉/降级最后一位管理员」的并发安全判定：锁住后当前读，别人再提交也看得到。
    public List<String> lockAdminIds() {
        return jdbc.queryForList("SELECT id FROM app_user WHERE is_admin = true FOR UPDATE", String.class);
    }

    public void updateAdmin(String id, boolean admin) {
        jdbc.update("UPDATE app_user SET is_admin = ? WHERE id = ?", admin, id);
    }

    /// 管理端点的实时角色判定：不信任会话里登录时留存的权利，降级立即生效。
    public boolean isAdmin(String id) {
        List<Boolean> rows = jdbc.query("SELECT is_admin FROM app_user WHERE id = ?",
                (rs, rowNum) -> rs.getBoolean(1), id);
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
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
