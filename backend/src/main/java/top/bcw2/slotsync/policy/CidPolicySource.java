package top.bcw2.slotsync.policy;

import java.util.List;
import java.util.Optional;

/// cid 策略来源（控制面库 `client_namespace.policy_json`）。
///
/// 保留 cron 与数据面策略只读端点都经此接口，避免跨包直接摸 cp 表；实现见 [JdbcCidPolicySource]。
public interface CidPolicySource {

    /// 全部 (user, cid, policy_json)。
    List<CidPolicyEntry> all();

    /// 单个 cid 的原始策略 JSON；cid 不存在（或已删除）返回空。
    Optional<String> policyJson(String userId, String cid);
}
