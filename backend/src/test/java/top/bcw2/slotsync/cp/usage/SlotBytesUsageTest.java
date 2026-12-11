package top.bcw2.slotsync.cp.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import top.bcw2.slotsync.storage.SlotStorage;

class SlotBytesUsageTest {

    @Test
    void delegatesToTheStorageAggregate() {
        SlotStorage storage = mock(SlotStorage.class);
        when(storage.totalBytes("alice")).thenReturn(42L);

        assertThat(new SlotBytesUsage(storage).usedBytes("alice")).isEqualTo(42L);
    }

    /// 用量必须走「用户总用量」聚合（保留内容字节，含历史版本），不是「最新版本大小之和」。
    @Test
    void asksForTheUserTotal() {
        SlotStorage storage = mock(SlotStorage.class);

        new SlotBytesUsage(storage).usedBytes("bob");

        verify(storage).totalBytes("bob");
    }
}
