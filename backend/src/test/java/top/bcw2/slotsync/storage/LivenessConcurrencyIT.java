package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import top.bcw2.slotsync.config.GcProperties;
import top.bcw2.slotsync.config.MetadataArchiveProperties;
import top.bcw2.slotsync.dp.CidChecker;
import top.bcw2.slotsync.dp.NamespaceCidChecker;
import top.bcw2.slotsync.gc.LivenessGc;
import top.bcw2.slotsync.it.TestDatabases;
import top.bcw2.slotsync.metadata.MetadataArchiveService;

/// C1–C6：并发与权威重查（issue #12）。
///
/// 写、删、GC 都先锁 `cid_liveness` 那一行；这里用真库验证这层序列化在各种交错下仍成立。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LivenessConcurrencyIT {

    private TestDatabases db;

    private JdbcSlotStorage storage;

    private LivenessGc gc;

    private MetadataArchiveService archive;

    @BeforeAll
    void setUpDatabase() {
        this.db = TestDatabases.create();
        this.db.migrateCp();
        this.db.migrateDp();
        this.storage = this.db.storage();
        this.archive = newArchive();
        this.gc = new LivenessGc(this.db.liveness(),
                new NamespaceCidChecker(this.db.cp()), this.db.dpTx(), new GcProperties(), this.archive);
    }

    private static MetadataArchiveService newArchive() {
        MetadataArchiveProperties properties = new MetadataArchiveProperties();
        properties.setEnabled(false);
        properties.setDirectory(Path.of(System.getProperty("java.io.tmpdir"),
                "slotsync-archive-concurrency-it-" + UUID.randomUUID()).toString());
        return new MetadataArchiveService(incarnationId -> List.of(), properties);
    }

    @AfterAll
    void closeDatabase() {
        this.db.close();
    }

    @BeforeEach
    void clean() {
        this.db.clean();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    /// C1：删除提交后的写落到新 incarnation，旧数据保持不可见。
    @Test
    void writeAfterDeleteStartsANewIncarnation() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("old"));
        this.storage.delete("u1", "c1", "s1");

        this.storage.put("u1", "c1", "s1", bytes("new"));

        assertThat(this.db.count("slot_incarnation")).isEqualTo(2);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("new"));
        assertThat(this.storage.listVersions("u1", "c1", "s1", 0, 100).total()).isEqualTo(1);
        assertThat(this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot_incarnation WHERE retired = 0", Long.class)).isEqualTo(1);
        assertThat(this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot_incarnation WHERE retired = 1", Long.class)).isEqualTo(1);
    }

    /// C2：并发 PUT / DELETE 只会有一个 live incarnation，live slot 也不会重复。
    @Test
    void concurrentPutsAndDeletesKeepAtMostOneLiveIncarnation() throws Exception {
        this.db.createCid("u1", "c1");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> writer = pool.submit(() -> {
            start.await();
            for (int i = 0; i < 20; i++) {
                this.storage.put("u1", "c1", "s1", bytes("v" + i));
            }
            return null;
        });
        Future<?> deleter = pool.submit(() -> {
            start.await();
            for (int i = 0; i < 20; i++) {
                this.storage.delete("u1", "c1", "s1");
            }
            return null;
        });
        try {
            start.countDown();
            writer.get(60, TimeUnit.SECONDS);
            deleter.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot_incarnation WHERE retired = 0", Long.class))
                .isLessThanOrEqualTo(1L);
        assertThat(this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot s JOIN slot_incarnation i ON i.id = s.incarnation_id "
                        + "WHERE i.retired = 0", Long.class))
                .isLessThanOrEqualTo(1L);
        // 不管最后停在写还是删，live 数据都必须自洽
        SlotValue value = this.storage.get("u1", "c1", "s1");
        if (value != null) {
            assertThat(value.content()).isNotNull();
            assertThat(this.storage.list("u1", "c1", 0, 10).total()).isEqualTo(1);
        } else {
            assertThat(this.storage.list("u1", "c1", 0, 10).total()).isZero();
        }
    }

    /// C3：并发双删只有一个成功，另一个幂等地返回 false；retire 只发生一次。
    @Test
    void doubleDeleteIsIdempotent() throws Exception {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("x"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> first = pool.submit(() -> {
            start.await();
            return this.storage.delete("u1", "c1", "s1");
        });
        Future<Boolean> second = pool.submit(() -> {
            start.await();
            return this.storage.delete("u1", "c1", "s1");
        });
        try {
            start.countDown();
            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
        assertThat(this.db.dp().queryForObject(
                "SELECT retired FROM slot_incarnation", Boolean.class)).isTrue();
    }

    /// C4：写与 GC 回收交错执行，不产生「live 指针指向已回收数据」的悬挂状态。
    @Test
    void gcAndWritesInterleaveWithoutDanglingLiveRows() throws Exception {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("seed"));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<?> writer = pool.submit(() -> {
            start.await();
            for (int i = 0; i < 15; i++) {
                this.storage.put("u1", "c1", "s1", bytes("w" + i));
                this.storage.delete("u1", "c1", "s1");
            }
            return null;
        });
        Future<?> collector = pool.submit(() -> {
            start.await();
            for (int i = 0; i < 15; i++) {
                this.gc.purgeOnce();
            }
            return null;
        });
        try {
            start.countDown();
            writer.get(60, TimeUnit.SECONDS);
            collector.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        this.gc.purgeOnce();

        // 每个 live slot 的 version 必须还能找到对应版本行（外键 + 顺序保证）。
        Long dangling = this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot s LEFT JOIN slot_version v ON v.id = s.version "
                        + "WHERE v.id IS NULL", Long.class);
        assertThat(dangling).isZero();
        // 最终没有 live incarnation（最后一次操作是 delete）
        assertThat(this.db.dp().queryForObject(
                "SELECT COUNT(*) FROM slot_incarnation WHERE retired = 0", Long.class)).isZero();
    }

    /// C5：序列化点上的失败（这里注入「问控制面」失败）只影响这一轮，下一轮重试成功。
    @Test
    void failedRoundKeepsTheIdentityForTheNextRetry() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("x"));
        this.db.deleteCid("u1", "c1");
        NamespaceCidChecker real = new NamespaceCidChecker(this.db.cp());
        AtomicInteger calls = new AtomicInteger();
        CidChecker flaky = new CidChecker() {
            @Override
            public boolean exists(String userId, String cid) {
                return real.exists(userId, cid);
            }

            @Override
            public boolean existsById(String cidId) {
                if (calls.getAndIncrement() == 0) {
                    throw new IllegalStateException("cp temporarily down");
                }
                return real.existsById(cidId);
            }
        };
        LivenessGc flakyGc = new LivenessGc(this.db.liveness(), flaky, this.db.dpTx(), new GcProperties(),
                this.archive);

        LivenessGc.PurgeReport first = flakyGc.purgeOnce();
        assertThat(first.kept()).isEqualTo(1);
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);

        LivenessGc.PurgeReport second = flakyGc.purgeOnce();
        assertThat(second.identities()).isEqualTo(1);
        assertThat(this.db.count("cid_liveness")).isZero();
    }

    /// C6：自动重试必须重新查控制面。同名 cid 删除再注册后，重试拿到新身份，
    /// 旧身份的数据被就地回收，不会挂到新身份上。
    @Test
    void retryReReadsTheAuthoritativeIdentity() {
        String oldCidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("old"));
        long oldIncarnation = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));

        this.db.deleteCid("u1", "c1");
        String newCidId = this.db.createCid("u1", "c1");

        this.storage.put("u1", "c1", "s1", bytes("new"));

        assertThat(newCidId).isNotEqualTo(oldCidId);
        assertThat(this.db.dp().queryForObject(
                "SELECT cid_id FROM cid_liveness", String.class)).isEqualTo(newCidId);
        // 旧身份的数据已经被就地清掉，只剩新身份的一行
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(1);
        assertThat(number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class))).isGreaterThan(oldIncarnation);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("new"));
        Map<String, Object> version = this.db.dp().queryForMap(
                "SELECT incarnation_id FROM slot_version");
        assertThat(number(version.get("incarnation_id"))).isEqualTo(
                number(this.db.dp().queryForObject("SELECT id FROM slot_incarnation", Long.class)));
    }
}
