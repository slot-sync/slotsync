package top.bcw2.slotsync.gc;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import top.bcw2.slotsync.config.GcProperties;
import top.bcw2.slotsync.config.MetadataArchiveProperties;
import top.bcw2.slotsync.dp.NamespaceCidChecker;
import top.bcw2.slotsync.it.TestDatabases;
import top.bcw2.slotsync.metadata.ArchivedSlotMetadata;
import top.bcw2.slotsync.metadata.JdbcMetadataSnapshotSource;
import top.bcw2.slotsync.metadata.MetadataArchiveService;
import top.bcw2.slotsync.storage.JdbcSlotStorage;
import top.bcw2.slotsync.storage.VersionRef;

/// B1–B8：GC 轮次（issue #12）。
///
/// 只枚举 `cid_liveness` / `slot_incarnation`，按 cid_id 问控制面；死身份整体回收，
/// 活 cid 的数据不动；用户删掉的 slot（retired）也在这里物理回收。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LivenessGcIT {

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
                "slotsync-archive-gc-it-" + UUID.randomUUID()).toString());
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

    /// B1：控制面已经删掉的 cid，一轮 GC 把数据面清干净。
    @Test
    void deadCidIsPurgedCompletely() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("x"));
        this.db.deleteCid("u1", "c1");

        LivenessGc.PurgeReport report = this.gc.purgeOnce();

        assertThat(report.identities()).isEqualTo(1);
        assertThat(this.db.count("cid_liveness")).isZero();
        assertThat(this.db.count("slot_incarnation")).isZero();
        assertThat(this.db.count("slot")).isZero();
        assertThat(this.db.count("slot_version")).isZero();
        assertThat(this.db.count("slot_heat")).isZero();
    }

    /// B2：控制面还活着的 cid 一点不动。
    @Test
    void liveCidIsUntouched() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("keep"));

        LivenessGc.PurgeReport report = this.gc.purgeOnce();

        assertThat(report.identities()).isZero();
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
        assertThat(this.db.count("slot")).isEqualTo(1);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("keep"));
    }

    /// B3：账号级删除不需要枚举 cid_id——cp 里所有 cid 都没了，GC 就按身份逐个回收。
    @Test
    void accountLevelDeleteReclaimsEveryCidOfTheUser() {
        this.db.createCid("u1", "c1");
        this.db.createCid("u1", "c2");
        this.storage.put("u1", "c1", "s1", bytes("a"));
        this.storage.put("u1", "c2", "s2", bytes("b"));
        this.db.deleteCid("u1", "c1");
        this.db.deleteCid("u1", "c2");

        LivenessGc.PurgeReport report = this.gc.purgeOnce();

        assertThat(report.identities()).isEqualTo(2);
        assertThat(this.db.count("cid_liveness")).isZero();
        assertThat(this.db.count("slot")).isZero();
    }

    /// B4：删除提交后仍可能有一笔迟到写入补出一个死身份；它是有界的，下一轮一定清掉。
    @Test
    void lateWriteLeavesABoundedOrphanThatTheNextRoundClears() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("x"));
        this.db.deleteCid("u1", "c1");
        this.gc.purgeOnce();
        assertThat(this.db.count("cid_liveness")).isZero();

        // 模拟「检查通过、删除提交之后才落库」的写：直接补一个已死身份。
        String deadId = UUID.randomUUID().toString();
        this.db.dp().update(
                "INSERT INTO cid_liveness (user_id, cid, cid_id, alive, created_at) VALUES ('u1','c1',?,1,NOW(6))",
                deadId);
        this.db.dp().update(
                "INSERT INTO slot_incarnation (cid_id, sid, incarnation, retired, created_at) "
                        + "VALUES (?, 's1', 0, 0, NOW(6))", deadId);
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);

        LivenessGc.PurgeReport second = this.gc.purgeOnce();

        assertThat(second.identities()).isEqualTo(1);
        assertThat(this.db.count("cid_liveness")).isZero();
    }

    /// B5：身份删干净后同名 cid 重新注册，会拿到全新身份和全新 incarnation；
    /// 旧数据不可能挂到新身份上（B8：身份不复用）。
    @Test
    void recreatedCidGetsAFreshIdentityAndIncarnation() {
        String oldCidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("old"));
        long oldIncarnation = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));

        this.db.deleteCid("u1", "c1");
        this.gc.purgeOnce();
        String newCidId = this.db.createCid("u1", "c1");

        this.storage.put("u1", "c1", "s1", bytes("new"));

        assertThat(newCidId).isNotEqualTo(oldCidId);
        assertThat(this.db.dp().queryForObject(
                "SELECT cid_id FROM cid_liveness", String.class)).isEqualTo(newCidId);
        long newIncarnation = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));
        assertThat(newIncarnation).isGreaterThan(oldIncarnation);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("new"));
        assertThat(this.db.dp().queryForList(
                "SELECT DISTINCT incarnation_id FROM slot_version", Long.class))
                .containsExactly(newIncarnation);
    }

    /// B7：配额按库里真正存着的字节算——删除后、GC 前仍然占配额；GC 后释放。
    @Test
    void retiredDataStillCountsAgainstQuotaUntilReclaimed() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("0123456789"));

        assertThat(this.storage.totalBytes("u1", "c1")).isEqualTo(10);
        assertThat(this.storage.totalBytes("u1")).isEqualTo(10);

        this.storage.delete("u1", "c1", "s1");

        // retired 数据仍在库里，读路径不可见但配额不提前释放
        assertThat(this.storage.totalBytes("u1", "c1")).isEqualTo(10);
        assertThat(this.storage.totalBytes("u1")).isEqualTo(10);
        this.gc.purgeOnce();
        assertThat(this.storage.totalBytes("u1")).isZero();
    }

    /// B6：回收后重建同一个 (cid, sid)：新 incarnation 的版本号从 1 开始。
    @Test
    void recreatedSlotStartsAtVersionOne() {
        this.db.createCid("u1", "c1");
        VersionRef first = this.storage.put("u1", "c1", "s1", bytes("one"));
        VersionRef second = this.storage.put("u1", "c1", "s1", bytes("two"));
        assertThat(first.version()).isEqualTo(1);
        assertThat(second.version()).isEqualTo(2);
        assertThat(second.incarnation()).isEqualTo(first.incarnation());

        this.storage.delete("u1", "c1", "s1");
        this.gc.purgeOnce();

        VersionRef recreated = this.storage.put("u1", "c1", "s1", bytes("new"));
        assertThat(recreated.version()).isEqualTo(1);
        assertThat(recreated.incarnation()).isGreaterThan(first.incarnation());
        assertThat(this.storage.get("u1", "c1", "s1").version()).isEqualTo(recreated);
    }

    /// 热力图按 slot 名字聚合：同一个 sid 重建后历史活动仍然算在同一个 slot 上。
    @Test
    void heatIsAggregatedAcrossIncarnationsOfTheSameSlot() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("one"));
        this.storage.delete("u1", "c1", "s1");
        this.storage.put("u1", "c1", "s1", bytes("two"));

        assertThat(this.storage.heatmap("u1", "c1",
                java.time.LocalDate.now().minusDays(1), java.time.LocalDate.now()).get(0).count())
                .isEqualTo(2);
        this.gc.purgeOnce();
        assertThat(this.storage.heatmap("u1", "c1",
                java.time.LocalDate.now().minusDays(1), java.time.LocalDate.now()).get(0).count())
                .isEqualTo(2);
    }

    /// B7：用户删除的 slot（retired incarnation）在活 cid 下也会被物理回收；
    /// 重建后的 incarnation 编号继续单调递增。
    @Test
    void retiredIncarnationsAreReclaimedAndNumberingStaysMonotonic() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("old"));
        long oldIncarnation = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));
        this.storage.delete("u1", "c1", "s1");

        LivenessGc.PurgeReport report = this.gc.purgeOnce();

        assertThat(report.incarnations()).isEqualTo(1);
        assertThat(this.db.count("slot_incarnation")).isZero();
        assertThat(this.db.count("slot")).isZero();
        // 活身份还在
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);

        this.storage.put("u1", "c1", "s1", bytes("new"));
        long newIncarnation = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));
        assertThat(newIncarnation).isGreaterThan(oldIncarnation);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("new"));
    }

    /// B8（只读存活结构）：GC 不依赖数据行枚举——即使某个 slot 的 incarnation 早已
    /// 没有数据行，身份回收也照样按 liveness 行完成。
    @Test
    void identityPurgeDoesNotNeedToEnumerateDataRows() {
        this.db.createCid("u1", "c1");
        String cidId = this.db.cidId("u1", "c1");
        this.db.dp().update(
                "INSERT INTO cid_liveness (user_id, cid, cid_id, alive, created_at) VALUES ('u1','c1',?,1,NOW(6))",
                cidId);
        this.db.deleteCid("u1", "c1");

        LivenessGc.PurgeReport report = this.gc.purgeOnce();

        assertThat(report.identities()).isEqualTo(1);
        assertThat(this.db.count("cid_liveness")).isZero();
        List<Map<String, Object>> noSlots = this.db.rows("SELECT * FROM slot");
        assertThat(noSlots).isEmpty();
    }

    /// GC 物理删除前归档 slot 元数据；cid 删除时归档记录也一起清掉。
    @Test
    void gcArchivesRemovedSlotMetadataAndPurgesArchiveWithCid() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("hello"));
        this.storage.delete("u1", "c1", "s1");

        MetadataArchiveProperties properties = new MetadataArchiveProperties();
        properties.setEnabled(true);
        properties.setDirectory(Path.of(System.getProperty("java.io.tmpdir"),
                "slotsync-archive-gc-enabled-" + UUID.randomUUID()).toString());
        MetadataArchiveService enabledArchive = new MetadataArchiveService(
                new JdbcMetadataSnapshotSource(this.db.dp()), properties);
        try {
            LivenessGc archiveGc = new LivenessGc(this.db.liveness(),
                    new NamespaceCidChecker(this.db.cp()), this.db.dpTx(), new GcProperties(), enabledArchive);
            archiveGc.purgeOnce();

            var archived = enabledArchive.findArchived("u1", "c1", "s1", null, 10);
            assertThat(archived).hasSize(1);
            assertThat(archived.get(0).metadata().size()).isEqualTo(5);
            assertThat(archived.get(0).metadata().version()).isEqualTo(1);
            assertThat(this.db.count("slot")).isZero();
            assertThat(this.db.count("metadata_archive_outbox")).isZero();

            this.db.deleteCid("u1", "c1");
            archiveGc.purgeOnce();
            assertThat(enabledArchive.findArchived("u1", "c1", "s1", null, 10)).isEmpty();
            assertThat(this.db.count("metadata_archive_outbox")).isZero();
        } finally {
            enabledArchive.close();
        }
    }

    /// 事务只写 outbox：归档 I/O 失败时 DB 数据仍已回收，事件与固定 archivedAt 留待下轮重试。
    @Test
    void failedArchiveWriteLeavesOutboxEventForIdempotentRetry() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("hello"));
        this.storage.delete("u1", "c1", "s1");

        MetadataArchiveProperties properties = new MetadataArchiveProperties();
        properties.setEnabled(true);
        properties.setDirectory(Path.of(System.getProperty("java.io.tmpdir"),
                "slotsync-archive-gc-retry-" + UUID.randomUUID()).toString());
        AtomicBoolean fail = new AtomicBoolean(true);
        MetadataArchiveService flakyArchive = new MetadataArchiveService(
                new JdbcMetadataSnapshotSource(this.db.dp()), properties) {
            @Override
            public Instant recordDeletion(List<ArchivedSlotMetadata> slots, Instant archivedAt) {
                if (fail.get()) {
                    throw new IllegalStateException("simulated archive write failure");
                }
                return super.recordDeletion(slots, archivedAt);
            }
        };
        try {
            LivenessGc archiveGc = new LivenessGc(this.db.liveness(),
                    new NamespaceCidChecker(this.db.cp()), this.db.dpTx(), new GcProperties(), flakyArchive);
            LivenessGc.PurgeReport failed = archiveGc.purgeOnce();
            assertThat(failed.kept()).isPositive();
            assertThat(this.db.count("slot")).isZero();
            assertThat(this.db.count("metadata_archive_outbox")).isEqualTo(1);
            assertThat(flakyArchive.findArchived("u1", "c1", "s1", null, 10)).isEmpty();

            List<Map<String, Object>> outbox = this.db.rows(
                    "SELECT archived_at FROM metadata_archive_outbox");
            Instant archivedAt = ((java.sql.Timestamp) outbox.get(0).get("archived_at")).toInstant();
            fail.set(false);
            archiveGc.purgeOnce();
            assertThat(this.db.count("metadata_archive_outbox")).isZero();
            var archived = flakyArchive.findArchived("u1", "c1", "s1", null, 10);
            assertThat(archived).hasSize(1);
            // The journal stores millisecond timestamps, while the DB TIMESTAMP(6) keeps
            // sub-millisecond precision from the injected clock.
            assertThat(archived.get(0).archivedAt())
                    .isEqualTo(archivedAt.truncatedTo(ChronoUnit.MILLIS));
        } finally {
            flakyArchive.close();
        }
    }
}
