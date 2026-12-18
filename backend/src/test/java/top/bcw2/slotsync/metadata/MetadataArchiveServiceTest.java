package top.bcw2.slotsync.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import top.bcw2.slotsync.config.MetadataArchiveProperties;

class MetadataArchiveServiceTest {

    @TempDir
    Path tempDir;

    private MetadataArchiveService service;

    @AfterEach
    void closeService() {
        if (service != null) {
            service.close();
        }
    }

    @Test
    void fiveSecondSamplesDeduplicateByFirstByte() throws IOException {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        AtomicReference<List<ArchivedSlotMetadata>> source = new AtomicReference<>(List.of(
                slot("u1", "c1", "s2", 2, 12, 200, "2026-01-15T09:00:00Z"),
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T08:00:00Z")));
        service = newService(clock, source);

        service.sample();
        clock.advance(Duration.ofSeconds(5));
        service.sample();
        clock.advance(Duration.ofSeconds(5));
        source.set(List.of(
                slot("u1", "c1", "s2", 2, 12, 200, "2026-01-15T09:00:00Z"),
                slot("u1", "c1", "s1", 2, 11, 100, "2026-01-15T10:00:10Z")));
        service.sample();

        Path dayFile = service.dayFile(LocalDate.of(2026, 1, 15));
        MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(dayFile);
        assertThat(journal.samples()).hasSize(3);
        // 第一条为完整数据；第二条相同只写 flag=1；第三条变化重新写 payload。
        assertThat(flags(Files.readAllBytes(dayFile))).containsExactly(0, 1, 0);
        // 快照内部按 (userId,cid,sid) 排序，数据源给反了也不影响去重。
        assertThat(journal.samples().get(0).slots()).extracting(ArchivedSlotMetadata::sid)
                .containsExactly("s1", "s2");
        assertThat(journal.samples().get(1).slots()).isEqualTo(journal.samples().get(0).slots());
        assertThat(journal.samples().get(2).slots().get(0).version()).isEqualTo(2L);

        Instant third = clock.instant();
        assertThat(service.tierOf(YearMonth.of(2026, 1))).isEqualTo(MetadataArchiveService.Tier.HOT);
        assertThat(service.latestSnapshot()).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(third);
        assertThat(service.snapshotAt(third.minusMillis(1))).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(third.minusSeconds(5));
        assertThat(service.snapshotAt(third.minusSeconds(10))).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(Instant.parse("2026-01-15T10:00:00Z"));
        assertThat(service.snapshotAt(third.minusSeconds(30))).isEmpty();
        assertThat(service.snapshotAt(Instant.parse("2026-01-15T09:59:59Z"))).isEmpty();
    }

    @Test
    void mergesDaySegmentsDeduplicatesAcrossDayBoundaryAndArchivesWith7z() throws IOException {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-30T23:59:55Z"));
        AtomicReference<List<ArchivedSlotMetadata>> source = new AtomicReference<>(List.of(
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-30T23:00:00Z")));
        service = newService(clock, source);

        service.sample(); // Jan 30 23:59:55
        clock.set(Instant.parse("2026-01-31T00:00:05Z"));
        service.sample(); // Jan 31 00:00:05，与上一条相同，但换了日文件，日文件内部仍以 flag=0 开头
        clock.set(Instant.parse("2026-01-31T12:00:00Z"));
        service.sample(); // Jan 31 12:00:00，同上

        Path jan31File = service.dayFile(LocalDate.of(2026, 1, 31));
        assertThat(flags(Files.readAllBytes(jan31File))).containsExactly(0, 1);
        assertThat(service.tierOf(YearMonth.of(2026, 1))).isEqualTo(MetadataArchiveService.Tier.HOT);

        // 进入 2 月：采样前先把 1 月所有日文件合并、7z 压缩并删除热文件。
        clock.set(Instant.parse("2026-02-01T00:00:10Z"));
        service.sample();

        YearMonth january = YearMonth.of(2026, 1);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.COLD);
        assertThat(service.coldArchivePath(january)).isRegularFile();
        assertThat(service.hotMonthDirectory(january)).doesNotExist();
        assertThat(service.tierOf(YearMonth.of(2026, 2))).isEqualTo(MetadataArchiveService.Tier.HOT);
        // 2 月第一条记录与 1 月最后一条相同，但属于新月份的新文件，必须是完整记录。
        assertThat(flags(Files.readAllBytes(service.dayFile(LocalDate.of(2026, 2, 1))))).containsExactly(0);

        // 冷取回会自动解压到 cache，并且合并文件里跨日的重复快照已被压成 flag=1。
        Optional<MetadataSnapshot> jan30 = service.snapshotAt(Instant.parse("2026-01-30T23:59:55Z"));
        assertThat(jan30).get().extracting(snapshot -> snapshot.sampledAt())
                .isEqualTo(Instant.parse("2026-01-30T23:59:55Z"));
        assertThat(service.snapshotAt(Instant.parse("2026-01-31T11:59:59Z"))).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(Instant.parse("2026-01-31T00:00:05Z"));
        assertThat(service.snapshotAt(Instant.parse("2026-01-31T12:00:00Z"))).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(Instant.parse("2026-01-31T12:00:00Z"));
        assertThat(service.snapshotAt(Instant.parse("2026-02-01T00:00:10Z"))).get()
                .extracting(snapshot -> snapshot.sampledAt()).isEqualTo(Instant.parse("2026-02-01T00:00:10Z"));
        assertThat(service.snapshotAt(Instant.parse("2026-01-01T00:00:00Z"))).isEmpty();

        Path cachedJanuary = service.cacheFile(january);
        assertThat(cachedJanuary).isRegularFile();
        byte[] mergedBytes = Files.readAllBytes(cachedJanuary);
        assertThat(ByteBuffer.wrap(mergedBytes).order(ByteOrder.BIG_ENDIAN).getLong())
                .isEqualTo(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
        assertThat(flags(mergedBytes)).containsExactly(0, 1, 1);
    }

    @Test
    void retrievesAcrossMonthsAndPrunesTheColdCache() throws IOException {
        MetadataArchiveProperties properties = properties();
        properties.setColdCacheMonths(1);
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T12:00:00Z"));
        AtomicReference<List<ArchivedSlotMetadata>> source = new AtomicReference<>(List.of(
                slot("u1", "c1", "jan", 1, 1, 10, "2026-01-15T11:00:00Z")));
        service = newService(properties, clock, source);

        service.sample();
        clock.set(Instant.parse("2026-02-15T12:00:00Z"));
        source.set(List.of(slot("u1", "c1", "feb", 1, 2, 20, "2026-02-15T11:00:00Z")));
        service.sample();
        clock.set(Instant.parse("2026-03-02T12:00:00Z"));
        source.set(List.of(slot("u1", "c1", "mar", 1, 3, 30, "2026-03-02T11:00:00Z")));
        service.sample();

        YearMonth january = YearMonth.of(2026, 1);
        YearMonth february = YearMonth.of(2026, 2);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.COLD);
        assertThat(service.tierOf(february)).isEqualTo(MetadataArchiveService.Tier.COLD);
        assertThat(service.tierOf(YearMonth.of(2026, 3))).isEqualTo(MetadataArchiveService.Tier.HOT);

        assertThat(service.snapshotAt(Instant.parse("2026-01-16T00:00:00Z"))).get()
                .extracting(snapshot -> snapshot.slots().get(0).sid()).isEqualTo("jan");
        assertThat(service.cacheFile(january)).isRegularFile();

        assertThat(service.snapshotAt(Instant.parse("2026-02-16T00:00:00Z"))).get()
                .extracting(snapshot -> snapshot.slots().get(0).sid()).isEqualTo("feb");
        assertThat(service.cacheFile(february)).isRegularFile();
        // coldCacheMonths=1：取回 2 月后，1 月的解压缓存被淘汰。
        assertThat(service.cacheFile(january)).doesNotExist();
        assertThat(service.snapshotAt(Instant.parse("2026-02-01T00:00:00Z"))).get()
                .extracting(snapshot -> snapshot.slots().get(0).sid()).isEqualTo("jan");

        // 3 月只有热数据，仍能读到；查询 1 月之前的时刻则从 1 月冷归档回放（不存在更早记录）。
        assertThat(service.snapshotAt(Instant.parse("2026-03-02T12:00:00Z"))).get()
                .extracting(snapshot -> snapshot.slots().get(0).sid()).isEqualTo("mar");
        assertThat(service.snapshotAt(Instant.parse("2025-12-31T23:59:59Z"))).isEmpty();
    }

    @Test
    void restartRecoversLastSnapshotForDeduplication() throws IOException {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        List<ArchivedSlotMetadata> slots = List.of(
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z"));
        AtomicReference<List<ArchivedSlotMetadata>> source = new AtomicReference<>(slots);
        service = newService(clock, source);
        service.sample();
        service.close();

        clock.advance(Duration.ofSeconds(5));
        service = newService(clock, source);
        service.sample();

        Path dayFile = service.dayFile(LocalDate.of(2026, 1, 15));
        assertThat(flags(Files.readAllBytes(dayFile))).containsExactly(0, 1);
        assertThat(MetadataJournalFormat.read(dayFile).samples()).hasSize(2);
    }

    private MetadataArchiveProperties properties() {
        MetadataArchiveProperties properties = new MetadataArchiveProperties();
        properties.setDirectory(tempDir.toString());
        properties.setColdCacheMonths(2);
        return properties;
    }

    private MetadataArchiveService newService(MutableClock clock,
            AtomicReference<List<ArchivedSlotMetadata>> source) {
        return newService(properties(), clock, source);
    }

    private MetadataArchiveService newService(MetadataArchiveProperties properties, MutableClock clock,
            AtomicReference<List<ArchivedSlotMetadata>> source) {
        SevenZipArchiver archiver = new SevenZipArchiver(properties);
        return new MetadataArchiveService(source::get, properties, clock, archiver);
    }

    private static ArchivedSlotMetadata slot(String userId, String cid, String sid,
            long version, long incarnation, long size, String updatedAt) {
        return new ArchivedSlotMetadata(userId, cid, sid, version, incarnation, size,
                Instant.parse(updatedAt));
    }

    private static List<Integer> flags(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        buffer.getLong();
        List<Integer> flags = new ArrayList<>();
        while (buffer.remaining() > 0) {
            int flag = buffer.get() & 0xFF;
            flags.add(flag);
            buffer.getInt();
            if (flag == 0) {
                int payloadLength = buffer.getInt();
                buffer.position(buffer.position() + payloadLength);
            }
        }
        return flags;
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void set(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            this.now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
