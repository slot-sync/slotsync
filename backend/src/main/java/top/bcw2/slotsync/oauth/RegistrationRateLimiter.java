package top.bcw2.slotsync.oauth;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/// 注册端点的来源 IP 限额（固定 1 小时窗口，进程内计数）。
///
/// 口径与 `RateLimitFilter` 一致：单实例部署、进程内状态，重启清零。多实例部署时每个
/// 实例各算一份，超额窗口会比配置宽——与项目其它限流器同样的已知取舍。
///
/// 计数表上限 10_000 条，超过整体清空：只影响限额精度，不影响功能。
public class RegistrationRateLimiter {

    private static final String UNKNOWN_SOURCE = "unknown";

    private static final int MAX_TRACKED = 10_000;

    private final int limit;

    private final Duration window;

    private final Clock clock;

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RegistrationRateLimiter(int limit) {
        this(limit, Duration.ofHours(1), Clock.systemUTC());
    }

    RegistrationRateLimiter(int limit, Duration window, Clock clock) {
        this.limit = limit;
        this.window = window;
        this.clock = clock;
    }

    /// 记一次注册尝试；超出窗口内限额返回 false（调用方回 429）。
    public boolean tryAcquire(String source) {
        if (this.limit <= 0) {
            return false;
        }
        String key = source == null || source.isBlank() ? UNKNOWN_SOURCE : source;
        long now = this.clock.millis();
        if (this.windows.size() >= MAX_TRACKED) {
            this.windows.clear();
        }
        Window window = this.windows.compute(key, (ignored, current) -> {
            if (current == null || now - current.startedAt() >= this.window.toMillis()) {
                return new Window(now, 1);
            }
            return new Window(current.startedAt(), current.count() + 1);
        });
        return window.count() <= this.limit;
    }

    private record Window(long startedAt, int count) {
    }
}
