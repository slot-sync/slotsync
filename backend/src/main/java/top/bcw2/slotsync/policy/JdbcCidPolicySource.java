package top.bcw2.slotsync.policy;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/// 从控制面库 `client_namespace` 读策略（cp 只读查询收口于此）。
@Repository
public class JdbcCidPolicySource implements CidPolicySource {

    private final JdbcTemplate cpJdbc;

    public JdbcCidPolicySource(@Qualifier("cpJdbcTemplate") JdbcTemplate cpJdbc) {
        this.cpJdbc = cpJdbc;
    }

    @Override
    public List<CidPolicyEntry> all() {
        return this.cpJdbc.query(
                "SELECT user_id, cid, policy_json FROM client_namespace",
                (rs, rowNum) -> new CidPolicyEntry(
                        rs.getString("user_id"), rs.getString("cid"), rs.getString("policy_json")));
    }

    @Override
    public Optional<String> policyJson(String userId, String cid) {
        List<String> rows = this.cpJdbc.query(
                "SELECT policy_json FROM client_namespace WHERE user_id = ? AND cid = ?",
                (rs, rowNum) -> rs.getString("policy_json"), userId, cid);
        return rows.stream().findFirst();
    }
}
