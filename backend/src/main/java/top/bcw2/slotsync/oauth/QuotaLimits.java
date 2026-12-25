package top.bcw2.slotsync.oauth;

/// 配额上限的生效值（issue #36）：管理员面板可改的运行时设置 + 按用户 / 按 cid 的覆盖。
///
/// {@link QuotaProperties} 只是 yaml 里的初始默认值。写路径的 {@link QuotaFilter}、存储层
/// 物化时的配额校验、以及 `GET /cp/v1/usage` 的 `quota_bytes` 都读这里，保证「面板改了
/// 上限，运行时就立刻以面板值为准」。
public interface QuotaLimits {

    long maxObjectBytes();

    long maxUserBytes(String userId);

    long maxCidBytes(String userId, String cid);

    /// 只有 yaml 默认值时的静态实现（测试与未启用管理面板的场景）。
    static QuotaLimits fixed(QuotaProperties properties) {
        return new QuotaLimits() {
            @Override
            public long maxObjectBytes() {
                return properties.getMaxObjectBytes();
            }

            @Override
            public long maxUserBytes(String userId) {
                return properties.getMaxUserBytes();
            }

            @Override
            public long maxCidBytes(String userId, String cid) {
                return properties.getMaxCidBytes();
            }
        };
    }
}
