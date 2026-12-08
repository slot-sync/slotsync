package top.bcw2.slotsync.policy;

/// cid 策略（policy-spec-v1.md §1 顶层形态）。
///
/// @param v        策略 spec 版本
/// @param retention 保留规则
public record CidPolicy(int v, RetentionPolicy retention) {

    public static final int CURRENT_VERSION = 1;
}
