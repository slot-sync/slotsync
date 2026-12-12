package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.dao.DataIntegrityViolationException;

import top.bcw2.slotsync.it.TestDatabases;

/// E1–E5：迁移（issue #12）。
///
/// 顺序与真实启动一致：先 Flyway 到最新（V9 拆旧主键），再跑 [LivenessBackfill] 回填。
/// E1 覆盖「先建 V8 旧数据、再升 V9」这条真实升级路径。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
class LivenessMigrationIT {

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void backfill(TestDatabases db) {
        new LivenessBackfill(db.dp(), db.cp(), db.liveness(), db.dpTx()).run(null);
    }

    /// 在 V8 schema 上插一条旧式 slot（还没有 incarnation_id）。
    private static void insertLegacySlot(TestDatabases db, String userId, String cid, String sid, byte[] content) {
        db.dp().update(
                "INSERT INTO slot_version (user_id, cid, sid, content, size, created_at, encoding, stored_size) "
                        + "VALUES (?, ?, ?, ?, ?, NOW(3), 'full', ?)",
                userId, cid, sid, content, content.length, content.length);
        Long version = db.dp().queryForObject(
                "SELECT MAX(id) FROM slot_version WHERE user_id = ? AND cid = ? AND sid = ?",
                Long.class, userId, cid, sid);
        db.dp().update(
                "INSERT INTO slot (user_id, cid, sid, version, size, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, NOW(3), NOW(3))",
                userId, cid, sid, version, content.length);
        db.dp().update(
                "INSERT INTO slot_heat (user_id, cid, sid, day, hits) VALUES (?, ?, ?, CURRENT_DATE, 3)",
                userId, cid, sid);
    }

    /// E1：启动迁移 + 回填；cp 里没有的孤儿 slot 直接清掉（设计稿「启动即清理」）。
    @Test
    void orphanSlotIsPurgedDuringStartupBackfill() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            db.migrateDp("8");
            String cidId = db.createCid("u1", "c1");
            insertLegacySlot(db, "u1", "c1", "s1", bytes("legacy"));
            insertLegacySlot(db, "u1", "orphan", "s1", bytes("orphan"));

            db.migrateDp();
            backfill(db);

            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM slot WHERE cid = 'orphan'", Long.class)).isZero();
            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM slot_version WHERE cid = 'orphan'", Long.class)).isZero();
            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM slot_heat WHERE cid = 'orphan'", Long.class)).isZero();

            Long incarnationId = db.dp().queryForObject(
                    "SELECT incarnation_id FROM slot WHERE cid = 'c1'", Long.class);
            assertThat(incarnationId).isNotNull();
            assertThat(db.dp().queryForObject(
                    "SELECT cid_id FROM cid_liveness WHERE cid = 'c1'", String.class)).isEqualTo(cidId);
            assertThat(db.liveness().liveIncarnation(cidId, "s1")).contains(incarnationId);
        }
    }

    /// E2：空库直接从零迁到最新；V9 与 cp V7 的 schema 变更都生效。
    @Test
    void emptyDatabaseMigratesToTheNewShape() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            db.migrateDp();

            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = 'cid_liveness'",
                    Long.class)).isEqualTo(1);
            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = 'slot_incarnation'",
                    Long.class)).isEqualTo(1);
            assertThat(db.cp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = 'deletion_tombstone'",
                    Long.class)).isZero();
            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.statistics "
                            + "WHERE table_schema = DATABASE() AND table_name = 'slot' "
                            + "AND index_name = 'uk_slot_incarnation'",
                    Long.class)).isPositive();
            assertThat(db.dp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.statistics "
                            + "WHERE table_schema = DATABASE() AND table_name = 'slot' "
                            + "AND index_name = 'PRIMARY'",
                    Long.class)).isZero();
        }
    }

    /// 同名 cid 在停机期间删掉再注册：旧身份的存量数据不能挂到新身份上。
    ///
    /// 现实升级路径里 V8 的 `LivenessBackfill` 已经建过 `cid_liveness`（旧 cid_id）；
    /// V9 启动回填发现 cp 已经是新 cid_id，必须把旧身份连同还没回填的旧行一起清掉。
    @Test
    void legacyRowsOfARecreatedCidAreNotAttachedToTheNewIdentity() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            db.migrateDp("8");
            String oldCidId = db.createCid("u1", "c1");
            insertLegacySlot(db, "u1", "c1", "s1", bytes("old-identity"));
            db.dp().update(
                    "INSERT INTO cid_liveness (user_id, cid, cid_id, alive, created_at) "
                            + "VALUES ('u1','c1',?,1,NOW(6))", oldCidId);
            db.deleteCid("u1", "c1");
            String newCidId = db.createCid("u1", "c1");

            db.migrateDp();
            backfill(db);

            assertThat(newCidId).isNotEqualTo(oldCidId);
            assertThat(db.dp().queryForObject(
                    "SELECT cid_id FROM cid_liveness", String.class)).isEqualTo(newCidId);
            assertThat(db.count("slot")).isZero();
            assertThat(db.count("slot_version")).isZero();
            assertThat(db.count("slot_heat")).isZero();
            assertThat(db.liveness().liveIncarnation(newCidId, "s1")).isEmpty();
        }
    }

    /// E3：存量 slot/版本/热力在迁移 + 回填之后仍然可读，且数据行归到新 incarnation。
    @Test
    void existingSlotStaysReadableAfterMigrationAndBackfill() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            db.migrateDp("8");
            String cidId = db.createCid("u1", "c1");
            insertLegacySlot(db, "u1", "c1", "s1", bytes("legacy-value"));

            db.migrateDp();
            backfill(db);
            JdbcSlotStorage storage = db.storage();

            assertThat(storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("legacy-value"));
            assertThat(storage.list("u1", "c1", 0, 10).total()).isEqualTo(1);
            assertThat(storage.listVersions("u1", "c1", "s1", 0, 10).total()).isEqualTo(1);
            assertThat(storage.totalBytes("u1", "c1")).isEqualTo("legacy-value".length());
            assertThat(storage.heatmap("u1", "c1", java.time.LocalDate.now().minusDays(1),
                    java.time.LocalDate.now()).get(0).count()).isEqualTo(3);

            Long incarnationId = db.liveness().liveIncarnation(cidId, "s1").orElseThrow();
            assertThat(db.dp().queryForObject(
                    "SELECT incarnation_id FROM slot", Long.class)).isEqualTo(incarnationId);
            assertThat(db.dp().queryForObject("SELECT hits FROM slot_heat", Long.class)).isEqualTo(3L);
            // E3：存量版本号保持原全局 id，不因迁移重新编号
            Long rowId = db.dp().queryForObject(
                    "SELECT id FROM slot_version WHERE cid = 'c1'", Long.class);
            Long publicVersion = db.dp().queryForObject(
                    "SELECT version FROM slot_version WHERE cid = 'c1'", Long.class);
            assertThat(publicVersion).isEqualTo(rowId);
        }
    }

    /// E4：迁移后的约束真的生威——FK RESTRICT 拦住父行早删，唯一键拦住重复 incarnation。
    @Test
    void constraintsAreEffectiveAfterMigration() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            db.migrateDp("8");
            String cidId = db.createCid("u1", "c1");
            insertLegacySlot(db, "u1", "c1", "s1", bytes("x"));
            db.migrateDp();
            backfill(db);
            Long incarnationId = db.dp().queryForObject(
                    "SELECT id FROM slot_incarnation", Long.class);

            assertThatThrownBy(() -> db.dp().update(
                    "DELETE FROM slot_incarnation WHERE id = ?", incarnationId))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.dp().update(
                    "DELETE FROM cid_liveness WHERE cid_id = ?", cidId))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.dp().update(
                    "INSERT INTO slot_incarnation (cid_id, sid, incarnation, retired, created_at) "
                            + "VALUES (?, 's1', ?, 0, NOW(6))",
                    cidId, db.dp().queryForObject(
                            "SELECT incarnation FROM slot_incarnation WHERE id = ?", Long.class, incarnationId)))
                    .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        }
    }

    /// E5：cp 不再有墓碑表（单向迁移；回滚只能靠备份）。
    @Test
    void controlPlaneNoLongerHasTheDeletionTombstoneTable() {
        try (TestDatabases db = TestDatabases.create()) {
            db.migrateCp();
            assertThat(db.cp().queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = 'deletion_tombstone'",
                    Long.class)).isZero();
        }
    }
}
