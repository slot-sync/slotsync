package top.bcw2.slotsync.oauth;

/// 用户已用字节数的派生来源钩子（k1 数据面落地前为 0）。
///
/// 配额判定在 {@link QuotaFilter} 中做「上限 vs 已用量 + 本次请求体」的比较；
/// 已用量是派生值，可从数据面全量重算，因此缓存/计数漂移不影响正确性——漂移只会
/// 让单次判断保守或宽松，管理员校准 API 属后续 phase。
@FunctionalInterface
public interface UserByteUsage {

    long usedBytes(String username);
}