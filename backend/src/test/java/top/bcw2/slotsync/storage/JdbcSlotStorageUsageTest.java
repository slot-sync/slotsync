package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.oauth.QuotaProperties;

class JdbcSlotStorageUsageTest {

    private static JdbcSlotStorage storage(JdbcTemplate jdbc) {
        return new JdbcSlotStorage(jdbc, mock(TransactionTemplate.class), mock(QuotaProperties.class),
                new LivenessStore(jdbc), (userId, cid) -> java.util.Optional.empty());
    }

    /// 用户总用量 = 所有未回收版本的字节（含历史版本）。
    @Test
    void sumsUnreclaimedVersionBytesForTheUser() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(any(String.class), eq(Long.class), eq("alice"))).thenReturn(123L);

        long bytes = storage(jdbc).totalBytes("alice");

        assertThat(bytes).isEqualTo(123L);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), eq("alice"));
        assertThat(sql.getValue())
                .contains("FROM slot_version")
                .contains("content_reclaimed = 0")
                // 旧口径是对 `slot`（当前值大小）求和 —— 会漏掉历史版本占用的字节
                .doesNotContain("FROM slot WHERE");
    }

    /// 单 cid 字节 = 该 cid 下未回收版本的字节。
    @Test
    void sumsUnreclaimedVersionBytesForOneCid() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(any(String.class), eq(Long.class), eq("alice"), eq("c1"))).thenReturn(7L);

        long bytes = storage(jdbc).totalBytes("alice", "c1");

        assertThat(bytes).isEqualTo(7L);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Long.class), eq("alice"), eq("c1"));
        assertThat(sql.getValue())
                .contains("FROM slot_version")
                .contains("content_reclaimed = 0")
                .doesNotContain("FROM slot WHERE");
    }

    /// 没有版本时聚合结果是 0，不是 null。
    @Test
    void treatsEmptyAggregateAsZero() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(any(String.class), eq(Long.class), eq("bob"))).thenReturn(null);

        assertThat(storage(jdbc).totalBytes("bob")).isZero();
    }
}
