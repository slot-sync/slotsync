package top.bcw2.slotsync.cp.usage;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import top.bcw2.slotsync.oauth.UserByteUsage;

/// 用户已用字节数：实时对数据面 `slot.size` 求和（派生值，可全量重算）。
///
/// 同时服务两个读取点，保证口径一致：
/// - 控制面 `GET /cp/v1/usage` 的 `used_bytes`；
/// - 数据面写路径配额判定（`QuotaFilter` 的「已用量 + 本次 body vs 用户总配额」）。
///
/// 只读 dp 库、不参与事务；GC 回收内容后 `slot.size` 仍按存续 slot 计（与「用量不承诺立刻收敛」一致）。
@Component
public class SlotBytesUsage implements UserByteUsage {

    private final JdbcTemplate dpJdbcTemplate;

    public SlotBytesUsage(@Qualifier("dpJdbcTemplate") JdbcTemplate dpJdbcTemplate) {
        this.dpJdbcTemplate = dpJdbcTemplate;
    }

    @Override
    public long usedBytes(String username) {
        Long sum = this.dpJdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(size), 0) FROM slot WHERE user_id = ?", Long.class, username);
        return sum == null ? 0L : sum;
    }
}