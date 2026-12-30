package top.bcw2.slotsync.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class StorageTelemetryTest {

    @Test
    void collectPublishesWholeDbGaugesAndPerUserDistribution() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        when(jdbc.queryForObject(contains("SUM(stored_size)"), eq(Long.class))).thenReturn(4096L);
        when(jdbc.queryForObject("SELECT COUNT(*) FROM slot", Long.class)).thenReturn(12L);
        when(jdbc.queryForObject("SELECT COUNT(*) FROM slot_version", Long.class)).thenReturn(40L);
        when(jdbc.queryForObject(contains("COUNT(DISTINCT user_id)"), eq(Long.class))).thenReturn(3L);
        when(jdbc.queryForList(contains("GROUP BY user_id"), eq(Long.class)))
                .thenReturn(List.of(1000L, 3000L, 96L));

        new StorageTelemetry(jdbc, registry).collect();

        assertThat(registry.get("slotsync.storage.bytes").gauge().value()).isEqualTo(4096);
        assertThat(registry.get("slotsync.storage.slots").gauge().value()).isEqualTo(12);
        assertThat(registry.get("slotsync.storage.versions").gauge().value()).isEqualTo(40);
        assertThat(registry.get("slotsync.storage.users").gauge().value()).isEqualTo(3);

        var perUser = registry.get("slotsync.storage.user.bytes").summary();
        assertThat(perUser.count()).isEqualTo(3);
        assertThat(perUser.totalAmount()).isEqualTo(4096);
        assertThat(perUser.max()).isEqualTo(3000);
        assertThat(registry.get("slotsync.storage.scan.duration").timer().count()).isEqualTo(1);
    }

    @Test
    void aFailedScanOnlyDropsOnePeriod() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        when(jdbc.queryForObject(contains("SUM(stored_size)"), eq(Long.class)))
                .thenThrow(new RuntimeException("db down"));

        new StorageTelemetry(jdbc, registry).collect();

        assertThat(registry.get("slotsync.storage.bytes").gauge().value()).isZero();
        assertThat(registry.get("slotsync.storage.scan.duration").timer().count()).isEqualTo(1);
    }
}
