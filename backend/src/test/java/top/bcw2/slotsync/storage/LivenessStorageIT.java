package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import top.bcw2.slotsync.it.TestDatabases;
import top.bcw2.slotsync.oauth.QuotaProperties;

/// A1–A7：数据面存储层（issue #12）。
///
/// 真库、真事务、真外键：懒创建、幂等、并发解析、命名空间失败、retire、约束、级联顺序。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LivenessStorageIT {

    private TestDatabases db;

    private JdbcSlotStorage storage;

    @BeforeAll
    void setUpDatabase() {
        this.db = TestDatabases.create();
        this.db.migrateCp();
        this.db.migrateDp();
        this.storage = this.db.storage();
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

    /// A1：首次写懒创建 cid_liveness + slot_incarnation，并把三张数据行都写上 incarnation_id。
    @Test
    void putLazilyCreatesLivenessIncarnationAndKeysEveryRow() {
        String cidId = this.db.createCid("u1", "c1");

        VersionRef version = this.storage.put("u1", "c1", "s1", bytes("hello"));

        Map<String, Object> liveness = this.db.dp().queryForMap(
                "SELECT user_id, cid, cid_id, alive FROM cid_liveness");
        assertThat(liveness.get("user_id")).isEqualTo("u1");
        assertThat(liveness.get("cid")).isEqualTo("c1");
        assertThat(liveness.get("cid_id")).isEqualTo(cidId);
        assertThat(liveness.get("alive")).isEqualTo(Boolean.TRUE);

        Map<String, Object> incarnation = this.db.dp().queryForMap(
                "SELECT id, cid_id, sid, incarnation, retired FROM slot_incarnation");
        long incarnationId = number(incarnation.get("id"));
        assertThat(incarnation.get("cid_id")).isEqualTo(cidId);
        assertThat(incarnation.get("sid")).isEqualTo("s1");
        assertThat(number(incarnation.get("incarnation"))).isEqualTo(incarnationId);
        assertThat(incarnation.get("retired")).isEqualTo(Boolean.FALSE);

        // 三张数据行都按 incarnation_id 落库（热力图按名字聚合，不挂 incarnation）
        assertThat(number(this.db.dp().queryForObject(
                "SELECT incarnation_id FROM slot", Long.class))).isEqualTo(incarnationId);
        assertThat(number(this.db.dp().queryForObject(
                "SELECT incarnation_id FROM slot_version", Long.class))).isEqualTo(incarnationId);
        assertThat(number(this.db.dp().queryForObject(
                "SELECT hits FROM slot_heat", Long.class))).isEqualTo(1);

        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("hello"));
        assertThat(this.storage.get("u1", "c1", "s1").version()).isEqualTo(version);
        assertThat(version.version()).isEqualTo(1);
        assertThat(version.incarnation()).isEqualTo(incarnationId);
    }

    /// A2：同一 slot 重复写复用同一个 incarnation（幂等；不会每次写都新建）。
    @Test
    void repeatedPutsJoinTheSameIncarnation() {
        this.db.createCid("u1", "c1");

        long first = this.storage.put("u1", "c1", "s1", bytes("one")).version();
        long second = this.storage.put("u1", "c1", "s1", bytes("two")).version();

        assertThat(second).isGreaterThan(first);
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
        assertThat(this.db.count("slot")).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(2);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("two"));
    }

    /// A3：并发写同一 (cid, sid) 只解析出一个 incarnation，版本全部挂在它下面。
    @Test
    void concurrentPutsResolveToExactlyOneIncarnation() throws Exception {
        this.db.createCid("u1", "c1");
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<VersionRef>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < writers; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return this.storage.put("u1", "c1", "s1", bytes("v" + index));
                }));
            }
            start.countDown();
            for (Future<VersionRef> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
        assertThat(this.db.count("slot")).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(writers);
        assertThat(this.db.count("cid_liveness")).isEqualTo(1);
        assertThat(this.db.dp().queryForList(
                "SELECT DISTINCT incarnation_id FROM slot_version", Long.class)).hasSize(1);
    }

    /// A4：控制面命名空间已经删掉时，写路径放弃写入，不落 orphan。
    @Test
    void writeWithoutNamespaceAbortsBeforeTouchingTheDatabase() {
        this.db.createCid("u1", "c1");
        this.db.deleteCid("u1", "c1");

        assertThatThrownBy(() -> this.storage.put("u1", "c1", "s1", bytes("late")))
                .isInstanceOf(CidGoneException.class);

        assertThat(this.db.count("cid_liveness")).isZero();
        assertThat(this.db.count("slot_incarnation")).isZero();
        assertThat(this.db.count("slot")).isZero();
        assertThat(this.db.count("slot_version")).isZero();
    }

    /// A5：删除只 retire 当前 incarnation，数据行保留给 GC；读路径立即看不到。
    @Test
    void deleteRetiresTheCurrentIncarnationAndHidesItFromReads() {
        this.db.createCid("u1", "c1");
        VersionRef version = this.storage.put("u1", "c1", "s1", bytes("bye"));

        assertThat(this.storage.delete("u1", "c1", "s1")).isTrue();

        assertThat(this.db.dp().queryForObject(
                "SELECT retired FROM slot_incarnation", Boolean.class)).isTrue();
        // 数据行还在（留给 GC）
        assertThat(this.db.count("slot")).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(1);
        assertThat(this.db.count("slot_heat")).isEqualTo(1);
        // 读路径看不到
        assertThat(this.storage.get("u1", "c1", "s1")).isNull();
        assertThat(this.storage.list("u1", "c1", 0, 100).total()).isZero();
        assertThat(this.storage.listVersions("u1", "c1", "s1", 0, 100).total()).isZero();
        assertThat(this.storage.getVersion("u1", "c1", "s1", version.version()).status())
                .isEqualTo(VersionContent.Status.NOT_FOUND);
        // 幂等：再删一次不新建 incarnation，也不报错
        assertThat(this.storage.delete("u1", "c1", "s1")).isFalse();
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
    }

    /// B8：同名 cid 删掉再注册后，一笔「仍带着旧身份」的迟到写必须放弃，
    /// 不能把旧数据写进新身份（新身份的数据保持不变，旧身份留给 GC）。
    @Test
    void lateWriteCarryingTheOldIdentityAbortsInsteadOfTouchingTheNewIdentity() {
        String oldCidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("old"));
        this.db.deleteCid("u1", "c1");
        String newCidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("new"));

        AtomicInteger lookups = new AtomicInteger();
        CidIdentitySource staleSource = (userId, cid) -> Optional.of(
                lookups.getAndIncrement() == 0 ? oldCidId : newCidId);
        QuotaProperties quota = new QuotaProperties();
        quota.setMaxUserBytes(64L * 1024 * 1024);
        JdbcSlotStorage late = new JdbcSlotStorage(
                this.db.dp(), this.db.dpTx(), quota, this.db.liveness(), staleSource);

        assertThatThrownBy(() -> late.put("u1", "c1", "s1", bytes("late")))
                .isInstanceOf(CidGoneException.class);

        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("new"));
        assertThat(this.db.dp().queryForObject(
                "SELECT cid_id FROM cid_liveness", String.class)).isEqualTo(newCidId);
        assertThat(this.db.count("slot_version")).isEqualTo(1);
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
    }

    /// A6：外键 RESTRICT 兜底——还有子行时父行删不掉；同一 incarnation 编号不能重复。
    @Test
    void foreignKeysRestrictParentsWithChildren() {
        String cidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("x"));
        long incarnationId = number(this.db.dp().queryForObject(
                "SELECT id FROM slot_incarnation", Long.class));

        assertThatThrownBy(() -> this.db.dp().update(
                "DELETE FROM slot_incarnation WHERE id = ?", incarnationId))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> this.db.dp().update(
                "DELETE FROM cid_liveness WHERE cid_id = ?", cidId))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> this.db.dp().update(
                "INSERT INTO slot_incarnation (cid_id, sid, incarnation, retired, created_at) "
                        + "VALUES (?, 's1', ?, 0, NOW(6))", cidId, incarnationId))
                .isInstanceOf(DuplicateKeyException.class);

        // 子行引用不存在的 incarnation：外键拒绝（A5）
        assertThatThrownBy(() -> this.db.dp().update(
                "INSERT INTO slot_version (user_id, cid, sid, incarnation_id, version, actor_id, "
                        + "content, size, created_at) "
                        + "VALUES ('u1', 'c1', 's1', 999999999, 1, 'u1', X'00', 1, NOW(3))"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /// A7：回收必须按「子 → 父」顺序，整条链能删干净。
    @Test
    void purgeDeletesChildrenThenParentsAndLeavesNoResidue() {
        String cidId = this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("a"));
        this.storage.put("u1", "c1", "s2", bytes("b"));

        this.db.liveness().purgeIdentity(cidId);
        this.db.liveness().deleteCid("u1", "c1");

        assertThat(this.db.count("slot_heat")).isZero();
        assertThat(this.db.count("slot_version")).isZero();
        assertThat(this.db.count("slot")).isZero();
        assertThat(this.db.count("slot_incarnation")).isZero();
        assertThat(this.db.count("cid_liveness")).isZero();
    }
}
