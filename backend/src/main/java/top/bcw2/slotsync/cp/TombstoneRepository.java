package top.bcw2.slotsync.cp;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 删除墓碑（control-plane-v1.md §3）：`(user_id, cid)`，`cid=''` 表示账号级。
///
/// 墓碑在删除事务内写入，GC 据此回收数据面残留，并在净化确认（复核无残留）后移除墓碑；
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

    /// 全部待净化的墓碑（按写入时间升序）。
    ///
    /// GC 逐条消费：cid 级墓碑清该 cid 的数据面数据，账号级墓碑（cid=''）清该用户全部 cid。
    public List<Tombstone> list() {
        return this.jdbc.query(
                "SELECT user_id, cid, created_at FROM deletion_tombstone ORDER BY created_at ASC",
                (rs, rowNum) -> new Tombstone(rs.getString("user_id"), rs.getString("cid"),
                        rs.getTimestamp("created_at").toInstant()));
    }

    /// 净化确认（复核无残留）后删除墓碑；不在则返回 false。
    public boolean delete(String userId, String cid) {
        return this.jdbc.update("DELETE FROM deletion_tombstone WHERE user_id = ? AND cid = ?", userId, cid) > 0;
    }

    /// 墓碑：粒度 `(user_id, cid)`，`cid=''` 表示账号级。
    public record Tombstone(String userId, String cid, Instant createdAt) {
    }
}