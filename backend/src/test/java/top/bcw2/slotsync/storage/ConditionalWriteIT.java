package top.bcw2.slotsync.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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

import top.bcw2.slotsync.it.TestDatabases;

/// issue #68：条件写在真库、真事务下的原子性。
@EnabledIfEnvironmentVariable(named = TestDatabases.URL_ENV, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConditionalWriteIT {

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

    private static WritePrecondition ifMatch(String tag) {
        return WritePrecondition.fromHeaders(tag, null);
    }

    private static WritePrecondition ifNoneMatch(String tag) {
        return WritePrecondition.fromHeaders(null, tag);
    }

    @Test
    void concurrentCreateOnlyLetsExactlyOneWriterWin() throws Exception {
        this.db.createCid("u1", "c1");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        this.storage.put("u1", "c1", "s1", bytes("v" + index), ifNoneMatch("*"));
                        successes.incrementAndGet();
                    } catch (PreconditionFailedException ex) {
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(successes.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(1);
        assertThat(this.storage.list("u1", "c1", 0, 10).total()).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(1);
        assertThat(this.storage.get("u1", "c1", "s1")).isNotNull();
    }

    @Test
    void staleTagLeavesBytesUnchangedAndReadable() {
        this.db.createCid("u1", "c1");
        this.storage.put("u1", "c1", "s1", bytes("original"));

        assertThatThrownBy(() -> this.storage.put("u1", "c1", "s1", bytes("replacement"),
                ifMatch("\"1:9\"")))
                .isInstanceOf(PreconditionFailedException.class);

        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("original"));
        assertThat(this.storage.get("u1", "c1", "s1").version().version()).isEqualTo(1);
        assertThat(this.db.count("slot_version")).isEqualTo(1);
    }

    @Test
    void failedPreconditionRollsBackTheLazyIncarnationCreation() {
        this.db.createCid("u1", "c1");

        assertThatThrownBy(() -> this.storage.put("u1", "c1", "s1", bytes("x"), ifMatch("*")))
                .isInstanceOf(PreconditionFailedException.class);

        assertThat(this.db.count("slot_incarnation")).isZero();
        assertThat(this.db.count("slot")).isZero();
        assertThat(this.db.count("slot_version")).isZero();
        assertThat(this.db.count("cid_liveness")).isZero();
    }

    @Test
    void conditionalDeleteWithMatchingTagRetiresAndWithStaleTagKeepsTheSlot() {
        this.db.createCid("u1", "c1");
        VersionRef version = this.storage.put("u1", "c1", "s1", bytes("value"));
        String tag = "\"" + version.token() + "\"";

        assertThatThrownBy(() -> this.storage.delete("u1", "c1", "s1", ifMatch("\"" + version.incarnation()
                + ":" + (version.version() + 1) + "\"")))
                .isInstanceOf(PreconditionFailedException.class);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("value"));

        assertThat(this.storage.delete("u1", "c1", "s1", ifMatch(tag))).isTrue();
        assertThat(this.storage.get("u1", "c1", "s1")).isNull();
        assertThat(this.db.count("slot_incarnation")).isEqualTo(1);
    }

    @Test
    void conditionalDeleteOnAMissingSlotFollowsTagSemantics() {
        this.db.createCid("u1", "c1");

        assertThatThrownBy(() -> this.storage.delete("u1", "c1", "s1", ifMatch("*")))
                .isInstanceOf(PreconditionFailedException.class);
        assertThat(this.storage.delete("u1", "c1", "s1", ifNoneMatch("*"))).isFalse();
    }

    @Test
    void aTagFromAnOldIncarnationNeverMatchesTheRecreatedSlot() {
        this.db.createCid("u1", "c1");
        VersionRef old = this.storage.put("u1", "c1", "s1", bytes("old"));
        this.storage.delete("u1", "c1", "s1");
        VersionRef current = this.storage.put("u1", "c1", "s1", bytes("new"));
        String oldTag = "\"" + old.token() + "\"";

        assertThat(current.incarnation()).isNotEqualTo(old.incarnation());
        assertThat(current.version()).isEqualTo(1);
        assertThatThrownBy(() -> this.storage.put("u1", "c1", "s1", bytes("changed"), ifMatch(oldTag)))
                .isInstanceOf(PreconditionFailedException.class);
        assertThatThrownBy(() -> this.storage.delete("u1", "c1", "s1", ifMatch(oldTag)))
                .isInstanceOf(PreconditionFailedException.class);
        // If-None-Match 只拒绝精确匹配：旧 incarnation 的 tag 不是当前版本，所以放行。
        VersionRef written = this.storage.put("u1", "c1", "s1", bytes("changed"), ifNoneMatch(oldTag));
        assertThat(written.version()).isEqualTo(2);
        assertThat(this.storage.get("u1", "c1", "s1").content()).isEqualTo(bytes("changed"));
    }
}
