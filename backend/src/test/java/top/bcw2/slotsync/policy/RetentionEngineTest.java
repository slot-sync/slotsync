package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.util.ArrayList;
// import java.util.HashMap;
import java.util.List;
// import java.util.Map;

import org.junit.jupiter.api.Test;

// import top.bcw2.slotsync.storage.SlotMeta;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionPage;
import top.bcw2.slotsync.storage.VersionRef;
import top.bcw2.slotsync.storage.VersionRow;
import top.bcw2.slotsync.storage.WritePrecondition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetentionEngineTest {

    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");

    private static RetentionPolicy policy(String rank, int top, boolean expireCheckpoint, boolean rescanReclaimed) {
        return new RetentionPolicy(new Window(1, Window.Unit.WEEK), 3_600_000_000L, top,
                RetentionPolicy.Rank.valueOf(rank), expireCheckpoint, rescanReclaimed);
    }

    /// v1: [t, t+2h) 存活 2h；v2: [t+2h, t+3h) 存活 1h；v3(latest): t+3h 起。
    private static FakeStorage threeVersions() {
        FakeStorage s = new FakeStorage();
        Instant t = NOW.minusSeconds(4 * 3600);
        s.add("1", t, false, false);
        s.add("2", t.plusSeconds(2 * 3600), false, false);
        s.add("3", t.plusSeconds(3 * 3600), false, false); // latest
        return s;
    }

    @Test
    void promotesLongestLivedAndReclaimsTheOther() {
        FakeStorage storage = threeVersions();
        new RetentionEngine(storage).scanSlot("u", "c", "s", policy("AGE", 1, false, false),
                NOW.minusSeconds(7 * 24 * 3600), NOW);
        assertEquals(List.of(1L), storage.checkpointed);
        assertEquals(List.of(2L), storage.reclaimed); // v2 非 checkpoint 被回收；latest(v3) 保留
    }

    @Test
    void neverReclaimsLatest() {
        FakeStorage storage = threeVersions();
        new RetentionEngine(storage).scanSlot("u", "c", "s", policy("AGE", 1, false, false),
                NOW.minusSeconds(7 * 24 * 3600), NOW);
        assertTrue(!storage.reclaimed.contains(3L));
    }

    @Test
    void shortLivedVersionIsNotCandidateAndGetsReclaimed() {
        FakeStorage storage = new FakeStorage();
        Instant t = NOW.minusSeconds(10 * 3600);
        storage.add("1", t, false, false);                 // 存活 1min（< 1h）
        storage.add("2", t.plusSeconds(60), false, false); // latest
        new RetentionEngine(storage).scanSlot("u", "c", "s", policy("AGE", 5, false, false),
                NOW.minusSeconds(7 * 24 * 3600), NOW);
        assertTrue(storage.checkpointed.isEmpty());
        assertEquals(List.of(1L), storage.reclaimed);
    }

    @Test
    void expireCheckpointReclaimsCheckpointOutsideWindow() {
        FakeStorage storage = new FakeStorage();
        Instant old = NOW.minusSeconds(30L * 24 * 3600); // 30 天前，窗口(1w)外
        storage.add("1", old, true, false);              // 已是 checkpoint
        storage.add("2", NOW.minusSeconds(1), false, false); // latest
        new RetentionEngine(storage).scanSlot("u", "c", "s", policy("AGE", 5, true, false),
                NOW.minusSeconds(7 * 24 * 3600), NOW);
        assertEquals(List.of(1L), storage.reclaimed);
    }

    @Test
    void checkpointOutsideWindowKeptWhenNotExpiring() {
        FakeStorage storage = new FakeStorage();
        Instant old = NOW.minusSeconds(30L * 24 * 3600);
        storage.add("1", old, true, false);
        storage.add("2", NOW.minusSeconds(1), false, false);
        new RetentionEngine(storage).scanSlot("u", "c", "s", policy("AGE", 5, false, false),
                NOW.minusSeconds(7 * 24 * 3600), NOW);
        assertTrue(storage.reclaimed.isEmpty());
    }

    /// 极简内存假实现：只实现引擎需要的读写。
    static final class FakeStorage implements SlotStorage {

        private final List<VersionRow> rows = new ArrayList<>();
        private final List<Long> checkpointed = new ArrayList<>();
        private final List<Long> reclaimed = new ArrayList<>();

        void add(String id, Instant createdAt, boolean checkpoint, boolean reclaimed) {
            rows.add(new VersionRow(Long.parseLong(id), createdAt, 1L, checkpoint, reclaimed));
        }

        @Override
        public List<VersionRow> listVersionRows(String user, String cid, String sid) {
            return new ArrayList<>(rows);
        }

        @Override
        public List<String> listSlotIds(String user, String cid) {
            return List.of("s");
        }

        @Override
        public List<String> listCids(String user) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void markCheckpoints(List<Long> versionIds) {
            checkpointed.addAll(versionIds);
        }

        @Override
        public void reclaimContents(List<Long> versionIds) {
            reclaimed.addAll(versionIds);
        }

        @Override
        public java.util.Optional<top.bcw2.slotsync.storage.StoredVersion> storedVersion(
                String user, String cid, String sid, long version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Long> patches(String user, String cid, String sid, long baseVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void materialize(String user, String cid, String sid, long version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deleteVersion(String user, String cid, String sid, long version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Optional<Long> latestCheckpoint(String user, String cid, String sid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VersionRef put(String user, String cid, String sid, byte[] content) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VersionRef put(String user, String cid, String sid, byte[] content,
                WritePrecondition precondition) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SlotValue get(String user, String cid, String sid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(String user, String cid, String sid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delete(String user, String cid, String sid, WritePrecondition precondition) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SlotPage list(String user, String cid, int offset, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VersionPage listVersions(String user, String cid, String sid, int offset, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VersionContent getVersion(String user, String cid, String sid, long version) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long totalBytes(String user, String cid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long totalBytes(String user) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.List<top.bcw2.slotsync.storage.HeatmapDay> heatmap(
                String user, String cid, java.time.LocalDate start, java.time.LocalDate end) {
            throw new UnsupportedOperationException();
        }
    }
}
