package top.bcw2.slotsync.dp;

/// cid 存在性校验接缝。
///
/// W1-A 用 [MockCidChecker]（全部视为存在）；J2/W2 接入控制面真实 cid 查询，替换 bean 实现即可，
/// 控制器无需改动。
public interface CidChecker {

    /// 该 user 名下是否存在 cid。
    boolean exists(String userId, String cid);
}
