package top.bcw2.slotsync.policy;

/// 保留规则（policy-spec-v1.md §1 retention 段）。
///
/// @param window            回看窗口：只考察创建时间落在窗口内的版本
/// @param minAgeMicros      存活时长门槛（µs）：存活 ≥ 此值才成为候选
/// @param top               每轮保留的候选数量上限
/// @param rank              top 排序依据
/// @param expireCheckpoint  窗口外 checkpoint 是否回收内容（false=永不回收）
/// @param rescanReclaimed   内容已回收的版本是否参加后续扫描（false=永久出局）
public record RetentionPolicy(
        Window window,
        long minAgeMicros,
        int top,
        Rank rank,
        boolean expireCheckpoint,
        boolean rescanReclaimed) {

    public enum Rank {
        /// 存活时长降序。
        AGE,
        /// 版本号新近度降序。
        RECENCY
    }
}
