package top.bcw2.slotsync.oauth;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/// 记录 access token 的「最后使用」时间。
///
/// 「使用」= 资源服务器 introspect 该 token 成功；数据面的每个请求都会 introspect，
/// 因此这里是判断某个 token 最近是否还在被使用的唯一可靠信号。
///
/// 之前 `GET /cp/v1/tokens` 的 `last_used_at` 直接返回签发时间（见 TokenRepository），
/// 与 `created_at` 几乎相同，用户没法据此判断某个设备上的 token 还有没有被用。
///
/// 写入节流：数据面每个请求都会走到这里，逐请求写库不可接受；
/// 同一 token 在节流窗口内只落一次库（默认 1 分钟）。
/// 读侧在 `TokenRepository.listActive` 里与 `oauth2_authorization` 联表读出。
@Component
public class TokenUsageRecorder {

    private static final Duration DEFAULT_WRITE_INTERVAL = Duration.ofMinutes(1);

    /// 节流表上限：token 被吊销后条目不会自动清理，超过上限整体清空
    /// （最坏情况是每个 token 多写一次库）。
    private static final int MAX_TRACKED = 10_000;

    private final JdbcTemplate jdbc;
    private final Duration writeInterval;
    private final Map<String, Long> lastWrittenAt = new ConcurrentHashMap<>();

    /// 容器用的构造器。
    ///
    /// 必须显式标注 `@Autowired`：本类有两个构造器，而 Spring 只有在
    /// 「唯一构造器」或「被 `@Autowired` 标注的构造器」这两种情况下才会自动挑选；
    /// 两个都没标时它会退回无参构造器，于是启动直接失败：
    /// `No default constructor found`（`TokenUsageRecorder` 是 `@Component`）。
    @Autowired
    public TokenUsageRecorder(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this(jdbc, DEFAULT_WRITE_INTERVAL);
    }

    TokenUsageRecorder(JdbcTemplate jdbc, Duration writeInterval) {
        this.jdbc = jdbc;
        this.writeInterval = writeInterval;
    }

    /// 记一次使用；同一 token 在节流窗口内不重复写库。
    public void record(String authorizationId, Instant usedAt) {
        if (authorizationId == null || authorizationId.isBlank()) {
            return;
        }
        long now = usedAt.toEpochMilli();
        Long previous = this.lastWrittenAt.get(authorizationId);
        if (previous != null && now - previous < this.writeInterval.toMillis()) {
            return;
        }
        this.jdbc.update("INSERT INTO token_usage (authorization_id, last_used_at) VALUES (?, ?) "
                + "ON DUPLICATE KEY UPDATE last_used_at = VALUES(last_used_at)",
                authorizationId, Timestamp.from(usedAt));
        if (this.lastWrittenAt.size() >= MAX_TRACKED) {
            this.lastWrittenAt.clear();
        }
        this.lastWrittenAt.put(authorizationId, now);
    }
}
