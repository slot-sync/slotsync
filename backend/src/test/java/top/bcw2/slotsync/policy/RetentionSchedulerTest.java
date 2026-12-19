package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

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
import static org.mockito.Mockito.mock;

class RetentionSchedulerTest {

    private final PolicySpecV1 parser = new PolicySpecV1(new ObjectMapper());

    private static String validPolicy() {
        return """
                {"v":1,"retention":{"window":"1w","min_age":3600000000,"top":1,"rank":"age","expire_checkpoint":false,"rescan_reclaimed":false}}
                """;
    }

    @Test
    void appliesPolicyPerCidAndSkipsInvalidPolicy() {
        FakeStorage storage = new FakeStorage();
        Instant now = Instant.now();
        storage.add("u1", "c1", "s1", 1, now.minusSeconds(3 * 3600));
        storage.add("u1", "c1", "s1", 2, now.minusSeconds(3600)); // latest
        RetentionScheduler scheduler = new RetentionScheduler(
                new FakePolicies(List.of(
                        new CidPolicyEntry("u1", "c1", validPolicy()),
                        new CidPolicyEntry("u2", "c2", "{not-json"))),
                parser, new RetentionScanCoordinator(new RetentionEngine(storage), mock(RetentionScanStateStore.class)));

        RetentionScheduler.ScanReport report = scheduler.scanOnce();

        assertEquals(1, report.scanned());
        assertEquals(1, report.skipped());
        assertTrue(storage.checkpointed.contains(1L));
    }

    private record FakePolicies(List<CidPolicyEntry> entries) implements CidPolicySource {
        @Override
        public List<CidPolicyEntry> all() {
            return entries;
        }

        @Override
        public Optional<String> policyJson(String userId, String cid) {
            return Optional.empty();
        }
    }

    static final class FakeStorage implements SlotStorage {

        private final Map<String, List<VersionRow>> rows = new HashMap<>();
        private final List<Long> checkpointed = new ArrayList<>();
        private final List<Long> reclaimed = new ArrayList<>();

        private static String key(String user, String cid) {
            return user + "\u0000" + cid;
        }

        void add(String user, String cid, String sid, long id, Instant createdAt) {
            rows.computeIfAbsent(key(user, cid), k -> new ArrayList<>())
                    .add(new VersionRow(id, createdAt, 1L, false, false));
        }

        @Override
        public List<VersionRow> listVersionRows(String user, String cid, String sid) {
            return new ArrayList<>(rows.getOrDefault(key(user, cid), List.of()));
        }

        @Override
        public List<String> listSlotIds(String user, String cid) {
            return rows.containsKey(key(user, cid)) ? List.of("s1") : List.of();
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
        public List<String> listCids(String user) {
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
    }
}
