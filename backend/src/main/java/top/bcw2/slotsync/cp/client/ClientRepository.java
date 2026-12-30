package top.bcw2.slotsync.cp.client;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// cid 命名空间与策略的存取（控制面库 `client_namespace`）。
///
/// 策略以原始 JSON 文本落库：读端点按原样返回，避免服务端重排字段/丢精度；
/// 合法性由 {@link top.bcw2.slotsync.policy.PolicySpecV1} 在写入前校验。
@Repository
public class ClientRepository {

    private final JdbcTemplate jdbc;

    public ClientRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<String> listCids(String userId) {
        return this.jdbc.queryForList(
                "SELECT cid FROM client_namespace WHERE user_id = ? ORDER BY cid ASC", String.class, userId);
    }

    public Optional<String> findPolicy(String userId, String cid) {
        List<String> rows = this.jdbc.query(
                "SELECT policy_json FROM client_namespace WHERE user_id = ? AND cid = ?",
                (rs, rowNum) -> rs.getString("policy_json"), userId, cid);
        return rows.stream().findFirst();
    }

    /// cid 的稳定身份（issue #12）：写路径拿它落数据面 `cid_liveness`。
    public Optional<String> cidId(String userId, String cid) {
        List<String> rows = this.jdbc.query(
                "SELECT cid_id FROM client_namespace WHERE user_id = ? AND cid = ?",
                (rs, rowNum) -> rs.getString("cid_id"), userId, cid);
        return rows.stream().findFirst();
    }

    public boolean exists(String userId, String cid) {
        Integer count = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM client_namespace WHERE user_id = ? AND cid = ?", Integer.class, userId, cid);
        return count != null && count > 0;
    }

    /// OAuth consent must not create a same-named namespace when this cid was
    /// explicitly shared with the principal. Data-plane checks still enforce
    /// the request-time grant, including client and sid-prefix restrictions.
    public boolean existsForAuthorization(String userId, String cid) {
        Integer count = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM client_namespace n WHERE n.cid = ? AND (n.user_id = ? OR EXISTS ("
                        + "SELECT 1 FROM cid_share s WHERE s.owner_id = n.user_id AND s.cid = n.cid "
                        + "AND s.grantee_id = ?))",
                Integer.class, cid, userId, userId);
        return count != null && count > 0;
    }

    public void insert(String userId, String cid, String policyJson) {
        Timestamp now = Timestamp.from(Instant.now());
        this.jdbc.update("INSERT INTO client_namespace (user_id, cid, cid_id, policy_json, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                userId, cid, UUID.randomUUID().toString(), policyJson, now, now);
    }

    public boolean updatePolicy(String userId, String cid, String policyJson) {
        return this.jdbc.update("UPDATE client_namespace SET policy_json = ?, updated_at = ? "
                        + "WHERE user_id = ? AND cid = ?",
                policyJson, Timestamp.from(Instant.now()), userId, cid) > 0;
    }

    public boolean delete(String userId, String cid) {
        return this.jdbc.update("DELETE FROM client_namespace WHERE user_id = ? AND cid = ?", userId, cid) > 0;
    }

    /// 删掉该用户的全部 cid 命名空间与策略（注销账号的级联动作）。
    public int deleteAll(String userId) {
        return this.jdbc.update("DELETE FROM client_namespace WHERE user_id = ?", userId);
    }
}