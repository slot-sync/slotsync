package top.bcw2.slotsync.dp;

/// cid 存在性校验接缝。
///
/// 生产实现是 [NamespaceCidChecker]：查控制面库的 cid 命名空间（`client_namespace`），
/// 控制面删 cid 时同事务删掉命名空间行，于是迟到的写入会被判「cid 不存在」→ 404，
/// 不会写进已删除的命名空间（orphan）。
///
/// [existsById] 是 GC 的「问控制面」：数据面枚举 `cid_liveness.cid_id`，逐个问这个身份
/// 是否还在控制面。账号级删除（cp 删掉该用户全部命名空间）同样会在这里表现为 false。
public interface CidChecker {

    /// 该 user 名下是否存在 cid。
    boolean exists(String userId, String cid);

    /// 控制面是否仍拥有这个 cid_id（issue #12：GC 按身份问存活）。
    boolean existsById(String cidId);
}
