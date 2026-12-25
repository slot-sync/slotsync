package top.bcw2.slotsync.metadata;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 在 GC 物理回收前读取被删除 incarnation 的 slot 元数据。
///
/// 这里故意不按 `retired = 0` 过滤：GC 已确认 incarnation retired，正要删除同一事务里的行。
@Component
public class JdbcMetadataSnapshotSource implements MetadataSnapshotSource {

    private static final String SQL = """
            SELECT l.user_id, l.cid, s.sid, v.version, s.incarnation_id, s.size, s.updated_at
            FROM slot s
            JOIN slot_version v ON v.id = s.version
            JOIN slot_incarnation i ON i.id = s.incarnation_id
            JOIN cid_liveness l ON l.cid_id = i.cid_id
            WHERE s.incarnation_id = ?
            ORDER BY l.user_id, l.cid, s.sid
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcMetadataSnapshotSource(@Qualifier("dpJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<ArchivedSlotMetadata> captureIncarnation(long incarnationId) {
        return jdbcTemplate.query(SQL, (rs, rowNum) -> {
            Timestamp updatedAt = rs.getTimestamp("updated_at");
            Instant updated = updatedAt == null ? Instant.EPOCH : updatedAt.toInstant();
            return new ArchivedSlotMetadata(
                    rs.getString("user_id"),
                    rs.getString("cid"),
                    rs.getString("sid"),
                    rs.getLong("version"),
                    rs.getLong("incarnation_id"),
                    rs.getLong("size"),
                    updated);
        }, incarnationId);
    }
}
