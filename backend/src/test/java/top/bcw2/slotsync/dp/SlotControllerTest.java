package top.bcw2.slotsync.dp;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.policy.LazyRetentionScanner;
import top.bcw2.slotsync.storage.SlotMeta;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionPage;
import top.bcw2.slotsync.storage.VersionRef;
import top.bcw2.slotsync.storage.VersionRow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SlotControllerTest {

    private SlotController controller;
    private FakeStorage storage;

    @BeforeEach
    void setUp() {
        storage = new FakeStorage();
        QuotaProperties quotaProperties = new QuotaProperties();
        quotaProperties.setMaxObjectBytes(1_048_576);
        controller = new SlotController(storage, new MockCidChecker(), quotaProperties,
                new DpListProperties(), mock(LazyRetentionScanner.class), mock(ChangeEventPublisher.class));
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("u", "", List.of()));
    }

    @Test
    void getMissingSlotReturns404() {
        ResponseEntity<?> response = controller.get("c1", "missing", null);
        assertEquals(404, response.getStatusCode().value());
    }

    @Test
    void oversizedPutReturns413() {
        byte[] big = new byte[1_048_577];
        ResponseEntity<?> response = controller.put("c1", "s1", big);
        assertEquals(413, response.getStatusCode().value());
    }

    @Test
    void invalidRangeReturns400() {
        ResponseEntity<?> response = controller.list("c1", 5, 2);
        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    void listSpanOverLimitReturns400() {
        // issue #13：单次 span 上限 1000；等于上限放行，超过 400。
        assertEquals(200, controller.list("c1", 0, 1000).getStatusCode().value());
        assertEquals(400, controller.list("c1", 0, 1001).getStatusCode().value());
    }

    @Test
    void malformedCidIsTreatedAsMissing() {
        // 形态非法的 cid 一律按不存在处理，否则会在非法 cid 命名的命名空间里留下数据。
        assertEquals(404, controller.get("client:c1:read", "s1", null).getStatusCode().value());
        assertEquals(404, controller.put("a b", "s1", new byte[0]).getStatusCode().value());
        assertEquals(404, controller.delete("bad!cid", "s1").getStatusCode().value());
        assertEquals(404, controller.list("bad!cid", null, null).getStatusCode().value());
    }

    @Test
    void deletedCidIsRejectedSoLateWritesDoNotCreateOrphans() {
        // 控制面删 cid 后命名空间就没了；迟到的写入必须 404，不能落进已删除的命名空间。
        QuotaProperties quotaProperties = new QuotaProperties();
        controller = new SlotController(storage, new MockCidChecker().deny("gone"), quotaProperties,
                new DpListProperties(), mock(LazyRetentionScanner.class), mock(ChangeEventPublisher.class));

        assertEquals(404, controller.put("gone", "s1", new byte[0]).getStatusCode().value());
        assertEquals(404, controller.get("gone", "s1", null).getStatusCode().value());
        assertEquals(404, controller.delete("gone", "s1").getStatusCode().value());
        assertEquals(404, controller.list("gone", null, null).getStatusCode().value());
    }

    @Test
    void conditionalGetReturns304WhenTheCachedVersionIsCurrent() {
        controller.put("c1", "s1", "x".getBytes(StandardCharsets.UTF_8));
        ResponseEntity<?> first = controller.get("c1", "s1", null);
        String etag = first.getHeaders().getETag();
        assertEquals(200, first.getStatusCode().value());
        assertEquals("\"1:1\"", etag);

        ResponseEntity<?> second = controller.get("c1", "s1", etag);
        assertEquals(304, second.getStatusCode().value());
        assertEquals(etag, second.getHeaders().getETag());
    }

    @Test
    void conditionalGetReturnsTheValueWhenTheVersionDiffers() {
        controller.put("c1", "s1", "x".getBytes(StandardCharsets.UTF_8));
        controller.put("c1", "s1", "y".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<?> response = controller.get("c1", "s1", "\"1:1\"");

        assertEquals(200, response.getStatusCode().value());
    }

    @Test
    void listWithoutRangeReturnsTotalOnly() {
        controller.put("c1", "a", "x".getBytes(StandardCharsets.UTF_8));
        controller.put("c1", "b", "yy".getBytes(StandardCharsets.UTF_8));
        ResponseEntity<?> response = controller.list("c1", null, null);
        assertEquals(200, response.getStatusCode().value());
        SlotListResponse body = assertInstanceOf(SlotListResponse.class, response.getBody());
        assertTrue(body.items().isEmpty());
        assertEquals(2L, body.total());
    }

    @Test
    void listWithRangeReturnsSortedPage() {
        controller.put("c1", "b", "x".getBytes(StandardCharsets.UTF_8));
        controller.put("c1", "a", "x".getBytes(StandardCharsets.UTF_8));
        controller.put("c1", "c", "x".getBytes(StandardCharsets.UTF_8));
        ResponseEntity<?> response = controller.list("c1", 0, 2);
        SlotListResponse body = assertInstanceOf(SlotListResponse.class, response.getBody());
        List<String> sids = body.items().stream().map(SlotMeta::sid).collect(Collectors.toList());
        assertEquals(List.of("a", "b"), sids);
        assertEquals(3L, body.total());
    }

    /// 纯内存假实现（测试不依赖 MySQL）。
    static final class FakeStorage implements SlotStorage {

        private final Map<String, SlotValue> map = new HashMap<>();
        private long nextId = 0;

        private static String key(String user, String cid, String sid) {
            return user + "\u0000" + cid + "\u0000" + sid;
        }

        @Override
        public VersionRef put(String user, String cid, String sid, byte[] content) {
            long id = ++nextId;
            VersionRef version = new VersionRef(1L, id);
            map.put(key(user, cid, sid), new SlotValue(version, content));
            return version;
        }

        @Override
        public SlotValue get(String user, String cid, String sid) {
            return map.get(key(user, cid, sid));
        }

        @Override
        public boolean delete(String user, String cid, String sid) {
            return map.remove(key(user, cid, sid)) != null;
        }

        @Override
        public SlotPage list(String user, String cid, int offset, int limit) {
            String prefix = user + "\u0000" + cid + "\u0000";
            List<SlotMeta> all = new ArrayList<>();
            for (Map.Entry<String, SlotValue> e : map.entrySet()) {
                if (!e.getKey().startsWith(prefix)) {
                    continue;
                }
                String sid = e.getKey().substring(prefix.length());
                all.add(SlotMeta.of(sid, e.getValue().version(),
                        e.getValue().content() == null ? 0 : e.getValue().content().length,
                        java.time.Instant.EPOCH));
            }
            all.sort(Comparator.comparing(SlotMeta::sid));
            long total = all.size();
            List<SlotMeta> page = all.stream()
                    .skip(Math.max(0, offset))
                    .limit(Math.max(0, limit))
                    .collect(Collectors.toList());
            return new SlotPage(page, total);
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
        public List<VersionRow> listVersionRows(String user, String cid, String sid) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> listSlotIds(String user, String cid) {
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
        public void markCheckpoints(List<Long> versionIds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void reclaimContents(List<Long> versionIds) {
            throw new UnsupportedOperationException();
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
    }
}
