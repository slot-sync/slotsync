package top.bcw2.slotsync.oauth;

import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 生效配额上限：管理员面板写入的实例设置 > yaml 默认，再叠加按用户 / 按 cid 的覆盖。
///
/// 每次调用都直接读控制面库，不缓存：管理员改完上限后下一个请求即生效（issue #36）。
@Component
public class DynamicQuotaLimits implements QuotaLimits {

    public static final String KEY_MAX_OBJECT_BYTES = "quota.max-object-bytes";
    public static final String KEY_MAX_USER_BYTES = "quota.max-user-bytes";
    public static final String KEY_MAX_CID_BYTES = "quota.max-cid-bytes";

    private final JdbcTemplate jdbc;
    private final QuotaProperties defaults;

    public DynamicQuotaLimits(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc, QuotaProperties defaults) {
        this.jdbc = jdbc;
        this.defaults = defaults;
    }

    @Override
    public long maxObjectBytes() {
        return setting(KEY_MAX_OBJECT_BYTES, defaults.getMaxObjectBytes());
    }

    /// 未按用户覆盖时生效的用户默认上限（已叠加实例设置）。
    public long defaultMaxUserBytes() {
        return setting(KEY_MAX_USER_BYTES, defaults.getMaxUserBytes());
    }

    /// 未按 cid 覆盖时生效的 cid 默认上限（已叠加实例设置）。
    public long defaultMaxCidBytes() {
        return setting(KEY_MAX_CID_BYTES, defaults.getMaxCidBytes());
    }

    @Override
    public long maxUserBytes(String userId) {
        List<Long> rows = jdbc.query("SELECT max_user_bytes FROM user_quota WHERE user_id = ?",
                (rs, rowNum) -> rs.getLong(1), userId);
        return rows.isEmpty() ? defaultMaxUserBytes() : rows.get(0);
    }

    @Override
    public long maxCidBytes(String userId, String cid) {
        List<Long> rows = jdbc.query(
                "SELECT max_cid_bytes FROM cid_quota WHERE user_id = ? AND cid = ?",
                (rs, rowNum) -> rs.getLong(1), userId, cid);
        return rows.isEmpty() ? defaultMaxCidBytes() : rows.get(0);
    }

    private long setting(String key, long fallback) {
        List<Long> rows = jdbc.query("SELECT setting_value FROM instance_setting WHERE setting_key = ?",
                (rs, rowNum) -> rs.getLong(1), key);
        return rows.isEmpty() ? fallback : rows.get(0);
    }
}
