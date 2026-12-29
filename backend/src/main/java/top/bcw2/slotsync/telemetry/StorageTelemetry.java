package top.bcw2.slotsync.telemetry;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 存储侧容量序列（#19 write-behind 决策输入③）：全库字节、slot/版本行数、用户数，
 * 以及「每用户保留字节」的分布——容量规划与倾斜都靠它。
 *
 * <p>不给每用户打标签：用户基数不可控，标签会让序列数随用户量线性爆炸。倾斜用
 * 分布（count/sum/max/分位数）表达，例如 max 远大于 p50 就说明少数用户占了大头。
 *
 * <p>口径与配额一致：保留内容字节（{@code content_reclaimed = 0} 的 {@code stored_size}
 * 之和），与 {@code SlotStorage#totalBytes} 同源。周期默认 5 分钟，可用
 * {@code slotsync.telemetry.*} 调整或整体关闭。
 */
@Component
@EnableConfigurationProperties(TelemetryProperties.class)
public class StorageTelemetry {

    private static final Logger log = LoggerFactory.getLogger(StorageTelemetry.class);

    private final JdbcTemplate jdbc;
    private final MeterRegistry registry;
    private final AtomicLong totalBytes = new AtomicLong();
    private final AtomicLong totalSlots = new AtomicLong();
    private final AtomicLong totalVersions = new AtomicLong();
    private final AtomicLong totalUsers = new AtomicLong();

    public StorageTelemetry(@Qualifier("dpJdbcTemplate") JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
        registry.gauge("slotsync.storage.bytes", totalBytes);
        registry.gauge("slotsync.storage.slots", totalSlots);
        registry.gauge("slotsync.storage.versions", totalVersions);
        registry.gauge("slotsync.storage.users", totalUsers);
    }

    @Scheduled(
            fixedDelayString = "${slotsync.telemetry.storage-scan-interval-ms:300000}",
            initialDelayString = "${slotsync.telemetry.storage-scan-initial-delay-ms:60000}")
    public void collect() {
        long start = System.nanoTime();
        try {
            Long bytes = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(stored_size), 0) FROM slot_version WHERE content_reclaimed = 0",
                    Long.class);
            totalBytes.set(bytes == null ? 0L : bytes);
            totalSlots.set(count("SELECT COUNT(*) FROM slot"));
            totalVersions.set(count("SELECT COUNT(*) FROM slot_version"));
            totalUsers.set(count("SELECT COUNT(DISTINCT user_id) FROM slot_version WHERE content_reclaimed = 0"));

            List<Long> perUser = jdbc.queryForList(
                    "SELECT SUM(stored_size) FROM slot_version WHERE content_reclaimed = 0 GROUP BY user_id",
                    Long.class);
            DistributionSummary summary = DistributionSummary.builder("slotsync.storage.user.bytes")
                    .description("Retained bytes per user, sampled every scan")
                    .baseUnit("bytes")
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry);
            perUser.forEach(value -> summary.record(value == null ? 0L : value));
        } catch (RuntimeException e) {
            // 采集失败只丢一个周期，不影响数据面。
            log.warn("storage telemetry scan failed: {}", e.toString());
        } finally {
            Timer.builder("slotsync.storage.scan.duration")
                    .description("Wall clock of one storage telemetry scan")
                    .register(registry)
                    .record(System.nanoTime() - start, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    private long count(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }
}
