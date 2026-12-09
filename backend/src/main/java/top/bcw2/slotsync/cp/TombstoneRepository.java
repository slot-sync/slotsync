package top.bcw2.slotsync.cp;

import java.sql.Timestamp;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 删除墓碑（control-plane-v1.md §3）：`(user_id, cid)`，`cid=''` 表示账号级。
///
/// 墓碑在删除事务内写入，GC 据此拒绝迟到写入并在净化完成后移除；
/// 控制面本身只负责写，不负责清扫。
@Repository
public class TombstoneRepository {

    private final JdbcTemplate jdbc;

    public TombstoneRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String userId, String cid) {
        this.jdbc.update("INSERT INTO deletion_tombstone (user_id, cid, created_at) VALUES (?, ?, ?)",
                userId, cid == null ? "" : cid, Timestamp.from(Instant.now()));
    }
}