package top.bcw2.slotsync.policy;

/// (user, cid, 策略原始 JSON) 三元组，供保留引擎按 cid 取策略。
public record CidPolicyEntry(String userId, String cid, String policyJson) {
}
