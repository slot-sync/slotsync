package top.bcw2.slotsync.cp.security;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 账号锁定表访问（控制面库 account_lockout）。
@Repository
public class AccountLockoutRepository {

    private final JdbcTemplate jdbc;

    public AccountLockoutRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<LockoutState> find(String userId) {
        return jdbc.query(
                "SELECT user_id, failures, locked_until, last_failure_at FROM account_lockout WHERE user_id = ?",
                (rs, rowNum) -> new LockoutState(
                        rs.getString("user_id"),
                        rs.getInt("failures"),
                        instant(rs.getTimestamp("locked_until")),
                        instant(rs.getTimestamp("last_failure_at"))),
                userId).stream().findFirst();
    }

    /// 失败计数 +1（行不存在则插入），不改 locked_until——锁定由调用方单独决定。
    public int recordFailure(String userId, Instant now) {
        jdbc.update("INSERT INTO account_lockout (user_id, failures, last_failure_at) VALUES (?, 1, ?) "
                        + "ON DUPLICATE KEY UPDATE failures = failures + 1, last_failure_at = VALUES(last_failure_at)",
                userId, Timestamp.from(now));
        return find(userId).map(LockoutState::failures).orElse(1);
    }

    public void lock(String userId, Instant lockedUntil) {
        jdbc.update("UPDATE account_lockout SET locked_until = ?, released_at = NULL, released_by = NULL "
                + "WHERE user_id = ?", Timestamp.from(lockedUntil), userId);
    }

    /// 手工解锁：清 locked_until 与计数，但保留 released_at/released_by 作为痕迹。
    public void release(String userId, Instant now, String actor) {
        jdbc.update("UPDATE account_lockout SET locked_until = NULL, failures = 0, released_at = ?, "
                + "released_by = ? WHERE user_id = ?", Timestamp.from(now), actor, userId);
    }

    /// 认证成功：清空计数与锁定（成功即证明是本人）。
    public void reset(String userId) {
        jdbc.update("UPDATE account_lockout SET failures = 0, locked_until = NULL WHERE user_id = ?", userId);
    }

    public void deleteAll(String userId) {
        jdbc.update("DELETE FROM account_lockout WHERE user_id = ?", userId);
    }

    /// 管理端列表：带上邮箱，便于运维定位；是否仍然生效由 service 过滤。
    public List<LockoutView> findLocked() {
        return jdbc.query("SELECT l.user_id, u.email, l.locked_until FROM account_lockout l "
                        + "JOIN app_user u ON u.id = l.user_id WHERE l.locked_until IS NOT NULL "
                        + "ORDER BY l.locked_until DESC",
                (rs, rowNum) -> new LockoutView(rs.getString("user_id"), rs.getString("email"),
                        instant(rs.getTimestamp("locked_until"))));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}