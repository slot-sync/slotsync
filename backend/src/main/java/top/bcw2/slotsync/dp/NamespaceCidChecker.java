package top.bcw2.slotsync.dp;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;

/// 真实 cid 校验：查控制面库的 cid 命名空间（`client_namespace`）。
///
/// 为什么数据面要查控制面：控制面删 cid / 注销账号时，会在**同一个事务**里删掉命名空间行
/// （`cp/client/ClientService.delete`、`cp/account/AccountService.deleteAccount`）。
/// 数据面写入前先确认命名空间还在，于是「凭证已经失效、但请求还在路上」的迟到写入会被
/// 判成 cid 不存在 → 404，不会把数据写进已经删除的命名空间（orphan）。
///
/// 用命名空间做这道拦截：命名空间行一直在（除非用户重新注册同名 cid），不会像墓碑那样
/// 在某个 GC 周期被删掉、之后才落下来的写入就再也拦不住。GC 的存活判定也用同一张表
/// （按 `cid_id` 查，见 [existsById]）。
public class NamespaceCidChecker implements CidChecker {

    private final JdbcTemplate jdbc;

    public NamespaceCidChecker(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean exists(String userId, String cid) {
        Integer count = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM client_namespace WHERE user_id = ? AND cid = ?",
                Integer.class, userId, cid);
        return count != null && count > 0;
    }

    /// GC 的身份存活查询：cid_id 是控制面在创建 cid 时分配的唯一身份。
    /// cid 删除/账号注销都会删掉命名空间行，因此这里返回 false 就是「可以回收了」。
    @Override
    public boolean existsById(String cidId) {
        Integer count = this.jdbc.queryForObject(
                "SELECT COUNT(*) FROM client_namespace WHERE cid_id = ?", Integer.class, cidId);
        return count != null && count > 0;
    }
}
