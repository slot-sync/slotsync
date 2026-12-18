package top.bcw2.slotsync.metadata;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 从数据面读取活跃 slot 的元数据。
///
/// 过滤条件与 [top.bcw2.slotsync.storage.JdbcSlotStorage#list] 一致：只取未 retire 的 incarnation；
/// 这里不分页、不按 cid 过滤，因为归档记录的是整个数据面在同一时刻的完整视图。
@Component
public class JdbcMetadataSnapshotSource implements MetadataSnapshotSource {

    private static final String SQL = """
            SELECT l.user_id, l.cid, s.sid, v.version, s.incarnation_id, s.size, s.updated_at
            FROM slot s
            JOIN slot_version v ON v.id = s.version
            JOIN slot_incarnation i ON i.id = s.incarnation_id
            JOIN cid_liveness l ON l.cid_id = i.cid_id
            WHERE i.retired = 0
            ORDER BY l.user_id, l.cid, s.sid
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcMetadataSnapshotSource(@Qualifier("dpJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<ArchivedSlotMetadata> capture() {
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
        });
    }
}
