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

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.policy.LazyRetentionScanner;
import top.bcw2.slotsync.storage.PreconditionFailedException;
import top.bcw2.slotsync.storage.SlotMeta;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionPage;
import top.bcw2.slotsync.storage.VersionRef;
import top.bcw2.slotsync.storage.VersionRow;
import top.bcw2.slotsync.storage.WritePrecondition;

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

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(ResponseEntity<?> response) {
        return new String((byte[]) response.getBody(), StandardCharsets.UTF_8);
    }

    @Test
    void conditionalPutWithMatchingTagWritesAndReturnsTheNewVersion() {
        controller.put("c1", "s1", bytes("one"));

        ResponseEntity<?> response = controller.put("c1", "s1", bytes("two"), "\"1:1\"", null);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(2L, body.get("version"));
        assertEquals(1L, body.get("incarnation"));
        assertEquals("two", text(controller.get("c1", "s1", null)));
    }

    @Test
    void conditionalPutWithStaleTagReturns412WithoutChangingTheSlot() {
        controller.put("c1", "s1", bytes("one"));

        ResponseEntity<?> response = controller.put("c1", "s1", bytes("two"), "\"1:9\"", null);

        assertEquals(412, response.getStatusCode().value());
        ApiError error = assertInstanceOf(ApiError.class, response.getBody());
        assertEquals("precondition_failed", error.error());
        ResponseEntity<?> current = controller.get("c1", "s1", null);
        assertEquals(200, current.getStatusCode().value());
        assertEquals("\"1:1\"", current.getHeaders().getETag());
        assertEquals("one", text(current));
    }

    @Test
    void putIfNoneMatchStarCreatesOnlyOnce() {
        assertEquals(200, controller.put("c1", "s1", bytes("one"), null, "*").getStatusCode().value());

        ResponseEntity<?> conflict = controller.put("c1", "s1", bytes("two"), null, "*");

        assertEquals(412, conflict.getStatusCode().value());
        assertEquals("precondition_failed",
                assertInstanceOf(ApiError.class, conflict.getBody()).error());
        ResponseEntity<?> current = controller.get("c1", "s1", null);
        assertEquals("\"1:1\"", current.getHeaders().getETag());
        assertEquals("one", text(current));
    }

    @Test
    void preconditionsOnAMissingSlotFollowTheTagSemantics() {
        assertEquals(412, controller.put("c1", "s1", bytes("x"), "*", null).getStatusCode().value());
        assertEquals(412,
                controller.put("c1", "s1", bytes("x"), "\"1:1\"", null).getStatusCode().value());
        assertEquals(412, controller.delete("c1", "s1", "*", null).getStatusCode().value());
        assertEquals(412, controller.delete("c1", "s1", "\"1:1\"", null).getStatusCode().value());
        assertEquals(200, controller.put("c1", "s2", bytes("x"), null, "\"1:1\"").getStatusCode().value());
        assertEquals(204, controller.delete("c1", "s3", null, "*").getStatusCode().value());
    }

    @Test
    void putIfNoneMatchTagRejectsOnlyWhenItMatchesTheCurrentVersion() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(412, controller.put("c1", "s1", bytes("two"), null, "\"1:1\"")
                .getStatusCode().value());
        assertEquals(200, controller.put("c1", "s1", bytes("two"), null, "\"1:9\"")
                .getStatusCode().value());
        assertEquals("two", text(controller.get("c1", "s1", null)));
    }

    @Test
    void tagListsAreSupportedForBothWriteHeaders() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(412, controller.put("c1", "s1", bytes("x"), "\"1:9\", \"8:8\"", null)
                .getStatusCode().value());
        assertEquals(200, controller.put("c1", "s1", bytes("x"), "\"1:9\", \"1:1\"", null)
                .getStatusCode().value());
        assertEquals(412, controller.put("c1", "s1", bytes("y"), null, "\"1:2\", \"9:9\"")
                .getStatusCode().value());
        assertEquals(200, controller.put("c1", "s1", bytes("y"), null, "\"1:1\", \"9:9\"")
                .getStatusCode().value());
    }

    @Test
    void blindDeleteIsIdempotent() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(204, controller.delete("c1", "s1").getStatusCode().value());
        assertEquals(204, controller.delete("c1", "s1").getStatusCode().value());
        assertEquals(404, controller.get("c1", "s1", null).getStatusCode().value());
    }

    @Test
    void conditionalDeleteRequiresAMatchingTag() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(412, controller.delete("c1", "s1", "\"1:9\"", null).getStatusCode().value());
        assertEquals(200, controller.get("c1", "s1", null).getStatusCode().value());
        assertEquals(204, controller.delete("c1", "s1", "\"1:1\"", null).getStatusCode().value());
        assertEquals(404, controller.get("c1", "s1", null).getStatusCode().value());
    }

    @Test
    void aTagFromAnOldIncarnationNeverMatches() {
        controller.put("c1", "s1", bytes("old"));
        controller.delete("c1", "s1");
        controller.put("c1", "s1", bytes("new"));

        ResponseEntity<?> get = controller.get("c1", "s1", "\"1:1\"");
        assertEquals(200, get.getStatusCode().value());
        assertEquals("\"2:1\"", get.getHeaders().getETag());
        assertEquals("new", text(get));
        assertEquals(412, controller.put("c1", "s1", bytes("x"), "\"1:1\"", null).getStatusCode().value());
        assertEquals(412, controller.delete("c1", "s1", "\"1:1\"", null).getStatusCode().value());
        assertEquals("new", text(controller.get("c1", "s1", null)));
    }

    @Test
    void weakValidatorsAreRejectedWith400OnEveryMethod() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(400, controller.get("c1", "s1", "W/\"1:1\"").getStatusCode().value());
        assertEquals(400, controller.get("c1", "s1", "\"1:1\", W/\"1:2\"").getStatusCode().value());
        assertEquals(400, controller.put("c1", "s1", bytes("x"), "W/\"1:1\"", null)
                .getStatusCode().value());
        assertEquals(400, controller.put("c1", "s1", bytes("x"), null, "W/\"1:1\"")
                .getStatusCode().value());
        assertEquals(400, controller.delete("c1", "s1", "W/\"1:1\"", null).getStatusCode().value());
        assertEquals(400, controller.delete("c1", "s1", null, "W/\"1:1\"").getStatusCode().value());
        assertEquals("one", text(controller.get("c1", "s1", null)));
    }

    @Test
    void unparseableTagsAreIgnoredOnGetButRejectedOnWrites() {
        controller.put("c1", "s1", bytes("one"));

        ResponseEntity<?> get = controller.get("c1", "s1", "not-a-tag");
        assertEquals(200, get.getStatusCode().value());
        assertEquals("\"1:1\"", get.getHeaders().getETag());
        assertEquals(400, controller.put("c1", "s1", bytes("x"), "not-a-tag", null)
                .getStatusCode().value());
        assertEquals(400, controller.put("c1", "s1", bytes("x"), null, "not-a-tag")
                .getStatusCode().value());
        assertEquals(400, controller.delete("c1", "s1", "not-a-tag", null).getStatusCode().value());
        assertEquals(400, controller.delete("c1", "s1", null, "not-a-tag").getStatusCode().value());
    }

    @Test
    void bothWriteHeadersAreEvaluated() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(412, controller.put("c1", "s1", bytes("x"), "\"1:1\"", "\"1:1\"")
                .getStatusCode().value());
        assertEquals(412, controller.put("c1", "s1", bytes("x"), "\"1:9\"", "\"9:9\"")
                .getStatusCode().value());
        assertEquals(200, controller.put("c1", "s1", bytes("x"), "\"1:1\"", "\"9:9\"")
                .getStatusCode().value());
    }

    @Test
    void oversizedPutReturns413EvenWhenThePreconditionFails() {
        controller.put("c1", "s1", bytes("one"));
        byte[] big = new byte[1_048_577];

        assertEquals(413, controller.put("c1", "s1", big, "\"1:9\"", null).getStatusCode().value());
        // 语法非法仍是 400，优先于大小检查。
        assertEquals(400, controller.put("c1", "s1", big, "not-a-tag", null).getStatusCode().value());
    }

    @Test
    void getIgnoresIfMatch() {
        controller.put("c1", "s1", bytes("one"));

        assertEquals(200, controller.get("c1", "s1", null, "\"9:9\"").getStatusCode().value());
    }

    /// 纯内存假实现（测试不依赖 MySQL）。条件语义与真存储一致：
    /// 解析当前值的前提失败抛 [PreconditionFailedException]；删除后重建换新 incarnation。
    static final class FakeStorage implements SlotStorage {

        private final Map<String, SlotValue> map = new HashMap<>();
        private final Map<String, Long> incarnationByKey = new HashMap<>();

        private static String key(String user, String cid, String sid) {
            return user + "\u0000" + cid + "\u0000" + sid;
        }

        @Override
        public VersionRef put(String user, String cid, String sid, byte[] content,
                WritePrecondition precondition) {
            String key = key(user, cid, sid);
            SlotValue current = map.get(key);
            if (!precondition.isSatisfiedBy(current == null ? null : current.version())) {
                throw new PreconditionFailedException();
            }
            long incarnation;
            long version;
            if (current == null) {
                incarnation = incarnationByKey.getOrDefault(key, 0L) + 1;
                incarnationByKey.put(key, incarnation);
                version = 1;
            } else {
                incarnation = current.version().incarnation();
                version = current.version().version() + 1;
            }
            VersionRef ref = new VersionRef(incarnation, version);
            map.put(key, new SlotValue(ref, content));
            return ref;
        }

        @Override
        public SlotValue get(String user, String cid, String sid) {
            return map.get(key(user, cid, sid));
        }

        @Override
        public boolean delete(String user, String cid, String sid, WritePrecondition precondition) {
            String key = key(user, cid, sid);
            SlotValue current = map.get(key);
            if (!precondition.isSatisfiedBy(current == null ? null : current.version())) {
                throw new PreconditionFailedException();
            }
            if (current == null) {
                return false;
            }
            map.remove(key);
            return true;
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
