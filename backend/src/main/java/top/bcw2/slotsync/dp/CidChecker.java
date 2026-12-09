package top.bcw2.slotsync.dp;

/// cid 存在性校验接缝。
///
/// 生产实现是 [NamespaceCidChecker]：查控制面库的 cid 命名空间（`client_namespace`），
/// 控制面删 cid 时同事务删掉命名空间行，于是迟到的写入会被判「cid 不存在」→ 404，
/// 不会写进已删除的命名空间（orphan）。
public interface CidChecker {

    /// 该 user 名下是否存在 cid。
    boolean exists(String userId, String cid);
}
