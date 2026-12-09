package top.bcw2.slotsync.cp.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SlotBytesUsageTest {

    @Test
    void sumsSlotSizesForUser() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("alice"))).thenReturn(42L);

        assertThat(new SlotBytesUsage(jdbc).usedBytes("alice")).isEqualTo(42L);
    }

    @Test
    void treatsEmptyAggregateAsZero() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("bob"))).thenReturn(null);

        assertThat(new SlotBytesUsage(jdbc).usedBytes("bob")).isZero();
    }
}