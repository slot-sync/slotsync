package top.bcw2.slotsync.policy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 保留扫描进度（dp 库 `retention_scan_state`）：cron 与懒扫描共享的"上次扫描时间"。
///
/// 持久化而非内存：重启不能把所有 cid 当成从未扫过。读不到（从未扫过）返回空。
@Repository
public class RetentionScanStateStore {

    private final JdbcTemplate dpJdbc;

    public RetentionScanStateStore(@Qualifier("dpJdbcTemplate") JdbcTemplate dpJdbc) {
        this.dpJdbc = dpJdbc;
    }

    public Optional<Instant> lastScannedAt(String userId, String cid) {
        List<Timestamp> rows = this.dpJdbc.query(
                "SELECT last_scanned_at FROM retention_scan_state WHERE user_id = ? AND cid = ?",
                (rs, rowNum) -> rs.getTimestamp("last_scanned_at"), userId, cid);
        return rows.stream().findFirst().map(Timestamp::toInstant);
    }

    public void markScanned(String userId, String cid, Instant at) {
        this.dpJdbc.update(
                "INSERT INTO retention_scan_state (user_id, cid, last_scanned_at) VALUES (?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE last_scanned_at = VALUES(last_scanned_at)",
                userId, cid, Timestamp.from(at));
    }
}
