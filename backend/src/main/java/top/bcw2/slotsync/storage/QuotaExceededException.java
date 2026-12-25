package top.bcw2.slotsync.storage;

/// 回收守卫：把依赖 delta 物化成全量后会超过用户配额（issue #18）。
///
/// 抛出即整体回滚：要么所有依赖版本变成自包含、要么什么都不改；checkpoint 保留，
/// 由 [JdbcSlotStorage] 在回滚后记录尝试次数与最后错误。
public class QuotaExceededException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public QuotaExceededException(String userId, long usedBytes, long limitBytes) {
        super("materializing the star would exceed the quota: user=" + userId
                + " used_bytes=" + usedBytes + " limit_bytes=" + limitBytes);
    }

    public QuotaExceededException(String userId, String cid, long usedBytes, long limitBytes) {
        super("materializing the star would exceed the cid quota: user=" + userId + " cid=" + cid
                + " used_bytes=" + usedBytes + " limit_bytes=" + limitBytes);
    }
}
