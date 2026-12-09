package top.bcw2.slotsync.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.TombstoneRepository.Tombstone;
import top.bcw2.slotsync.storage.SlotStorage;

/// 墓碑 GC 的行为约定：先清数据 → 复核残留 → 干净才删墓碑。
class TombstoneGcTest {

    private final TombstoneRepository tombstones = mock(TombstoneRepository.class);

    private final SlotStorage storage = mock(SlotStorage.class);

    private final TombstoneGc gc = new TombstoneGc(this.tombstones, this.storage);

    private static Tombstone tombstone(String userId, String cid) {
        return new Tombstone(userId, cid, Instant.EPOCH);
    }

    @Test
    void cidTombstoneClearsThatCidAndThenDropsTheTombstone() {
        when(this.tombstones.list()).thenReturn(List.of(tombstone("u1", "c1")));
        when(this.storage.listSlotIds("u1", "c1")).thenReturn(List.of("s1", "s2"), List.of());

        TombstoneGc.PurgeReport report = this.gc.purgeOnce();

        verify(this.storage).delete("u1", "c1", "s1");
        verify(this.storage).delete("u1", "c1", "s2");
        verify(this.tombstones).delete("u1", "c1");
        assertEquals(1, report.cleared());
        assertEquals(0, report.kept());
    }

    @Test
    void accountTombstoneClearsEveryCidOfTheUser() {
        when(this.tombstones.list()).thenReturn(List.of(tombstone("u1", "")));
        when(this.storage.listCids("u1")).thenReturn(List.of("c1", "c2"), List.of());
        when(this.storage.listSlotIds("u1", "c1")).thenReturn(List.of("s1"));
        when(this.storage.listSlotIds("u1", "c2")).thenReturn(List.of("s2"));

        this.gc.purgeOnce();

        verify(this.storage).delete("u1", "c1", "s1");
        verify(this.storage).delete("u1", "c2", "s2");
        verify(this.tombstones).delete("u1", "");
    }

    @Test
    void tombstoneSurvivesWhenResidueIsLeftBehind() {
        when(this.tombstones.list()).thenReturn(List.of(tombstone("u1", "c1")));
        // 清理期间又落进来一个 slot：复核有残留，墓碑必须留下轮再收。
        when(this.storage.listSlotIds("u1", "c1")).thenReturn(List.of("s1"), List.of("late"));

        TombstoneGc.PurgeReport report = this.gc.purgeOnce();

        verify(this.tombstones, never()).delete(anyString(), anyString());
        assertEquals(0, report.cleared());
        assertEquals(1, report.kept());
    }

    @Test
    void failedPurgeKeepsTheTombstoneAndDoesNotBlockOtherTombstones() {
        when(this.tombstones.list()).thenReturn(List.of(tombstone("u1", "c1"), tombstone("u1", "c2")));
        when(this.storage.listSlotIds("u1", "c1")).thenThrow(new IllegalStateException("dp down"));
        when(this.storage.listSlotIds("u1", "c2")).thenReturn(List.of(), List.of());

        TombstoneGc.PurgeReport report = this.gc.purgeOnce();

        verify(this.tombstones, never()).delete("u1", "c1");
        verify(this.tombstones).delete("u1", "c2");
        assertEquals(1, report.cleared());
        assertEquals(1, report.kept());
    }

    @Test
    void noTombstoneMeansNoDataTouched() {
        when(this.tombstones.list()).thenReturn(List.of());

        TombstoneGc.PurgeReport report = this.gc.purgeOnce();

        verify(this.storage, never()).delete(anyString(), anyString(), anyString());
        assertEquals(0, report.cleared());
        assertEquals(0, report.kept());
    }

    @Test
    void scheduledPurgeSwallowsFailuresSoTheSchedulerSurvives() {
        doThrow(new IllegalStateException("cp down")).when(this.tombstones).list();

        this.gc.scheduledPurge();
    }
}
