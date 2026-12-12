package top.bcw2.slotsync.storage;

import java.util.Optional;

/// 写路径查询控制面 cid 身份（`client_namespace.cid_id`）的接缝（issue #12）。
///
/// 数据面不把 cid 名字当身份：每次写都要问控制面「这个 cid 现在的 cid_id 是什么」。
/// 生产实现是 `cp.client.ClientRepository#cidId`；测试可以给一个内存替身。
/// 返回 empty 表示命名空间已经被删（控制面删除提交后）——写路径必须放弃，不能落 orphan。
@FunctionalInterface
public interface CidIdentitySource {

    Optional<String> cidId(String userId, String cid);
}
