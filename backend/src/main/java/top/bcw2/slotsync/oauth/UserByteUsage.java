package top.bcw2.slotsync.oauth;

/// 已用字节数的派生来源钩子（从数据面实时汇总）。
///
/// 配额判定在 {@link QuotaFilter} 中做「上限 vs 已用量 + 本次请求体」的比较；
@FunctionalInterface
public interface UserByteUsage {

    long usedBytes(String username);

    /// 某个 cid 下未回收版本的字节合计；默认 0 供只关心用户总量的旧实现使用。
    default long usedCidBytes(String username, String cid) {
        return 0L;
    }
}
