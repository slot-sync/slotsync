package top.bcw2.slotsync.cp.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.sql.Timestamp;

import org.springframework.beans.factory.annotation.Qualifier;

/// 认证尝试计数（控制面库 auth_attempt）。
///
/// 只记失败，不记成功：按 IP 的最大重试是「同一来源连续失败了多少次」，成功会自然
/// 让窗口滑过去（新的成功不会写行，但旧失败行按时间被窗口排除）。
@Repository
public class LoginAttemptRepository {

    private final JdbcTemplate jdbc;

    public LoginAttemptRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int countSince(String subject, Instant since) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_attempt WHERE subject = ? AND occurred_at >= ?",
                Integer.class, subject, Timestamp.from(since));
        return count == null ? 0 : count;
    }

    /// 记一次失败，并把该 subject 窗口外的旧行删掉（表大小只与活跃来源数成正比）。
    public void record(String subject, Instant now, Instant windowStart) {
        jdbc.update("INSERT INTO auth_attempt (subject, occurred_at) VALUES (?, ?)",
                subject, Timestamp.from(now));
        jdbc.update("DELETE FROM auth_attempt WHERE subject = ? AND occurred_at < ?",
                subject, Timestamp.from(windowStart));
    }
}