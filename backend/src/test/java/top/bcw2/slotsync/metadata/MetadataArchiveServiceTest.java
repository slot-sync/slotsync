package top.bcw2.slotsync.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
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
    void recordsDeletionEventsAndQueriesNewestFirstWithFilters() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);

        ArchivedSlotMetadata s1 = slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T08:00:00Z");
        ArchivedSlotMetadata s2 = slot("u1", "c1", "s2", 1, 12, 200, "2026-01-15T09:00:00Z");
        service.recordDeletion(List.of(s2, s1));

        clock.advance(Duration.ofMinutes(5));
        ArchivedSlotMetadata s1v2 = slot("u1", "c1", "s1", 2, 11, 150, "2026-01-15T10:04:00Z");
        service.recordDeletion(List.of(s1v2));
        clock.advance(Duration.ofMinutes(5));
        service.recordDeletion(List.of(slot("u2", "c1", "s1", 1, 13, 300, "2026-01-15T10:09:00Z")));

        List<ArchivedMetadataRecord> all = service.findArchived("u1", "c1", "s1", null, 10);
        assertThat(all).extracting(r -> r.metadata().version()).containsExactly(2L, 1L);
        assertThat(all).extracting(ArchivedMetadataRecord::archivedAt)
                .containsExactly(Instant.parse("2026-01-15T10:05:00Z"),
                        Instant.parse("2026-01-15T10:00:00Z"));

        assertThat(service.findArchived("u1", "c1", "s1", Instant.parse("2026-01-15T10:04:59Z"), 10))
                .extracting(r -> r.metadata().version()).containsExactly(1L);
        assertThat(service.findArchived("u1", "c1", "s1", null, 1))
                .extracting(r -> r.metadata().version()).containsExactly(2L);
        assertThat(service.findArchived("u2", "c1", "s1", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c2", "s1", null, 10)).isEmpty();
        assertThatThrownBy(() -> service.findArchived("u1", "c1", "s1", null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.findArchived("u1", "c1", "s1", null, 201))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void finalizeMergesColdAndHotDeduplicatesAndDeletesHotFiles() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-31T23:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        ArchivedSlotMetadata s1 = slot("u1", "c1", "s1", 1, 11, 100, "2026-01-31T22:00:00Z");
        ArchivedSlotMetadata s2 = slot("u1", "c1", "s2", 1, 12, 200, "2026-01-31T22:30:00Z");
        // 同一条记录在同一热日志中重复出现，合并时应去重。
        service.recordDeletion(List.of(s1));
        service.recordDeletion(List.of(s1));
        service.recordDeletion(List.of(s2));
        Path janDay = service.dayFile(LocalDate.of(2026, 1, 31));
        assertThat(janDay).isRegularFile();

        YearMonth january = YearMonth.of(2026, 1);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.HOT);
        assertThat(service.finalizeCompletedMonths(Instant.parse("2026-02-01T00:00:00Z"))).isEqualTo(1);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.COLD);
        assertThat(service.coldArchivePath(january)).isRegularFile();
        assertThat(service.hotMonthDirectory(january)).doesNotExist();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c1", "s2", null, 10)).hasSize(1);
        assertThat(service.cacheFile(january)).isRegularFile();

        // 模拟冷归档完成前又产生了 1 月的热日志（时钟回拨/部分失败重试）：再次归档必须合并旧冷归档。
        clock.set(Instant.parse("2026-01-31T23:00:00Z"));
        ArchivedSlotMetadata s3 = slot("u1", "c1", "s3", 1, 13, 300, "2026-01-31T23:00:00Z");
        service.recordDeletion(List.of(s1, s3));
        service.finalizeMonth(january);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.COLD);
        assertThat(service.hotMonthDirectory(january)).doesNotExist();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c1", "s2", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c1", "s3", null, 10)).hasSize(1);
    }

    @Test
    void failedFinalizeKeepsHotDataForRetry() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-31T23:00:00Z"));
        MetadataArchiveProperties properties = properties();
        SevenZipArchiver failing = new SevenZipArchiver(properties) {
            @Override
            public void compress(Path sourceFile, Path archiveFile) {
                throw new IllegalStateException("simulated 7z failure");
            }
        };
        service = new MetadataArchiveService(incarnationId -> List.of(), properties, clock, failing);
        service.recordDeletion(List.of(slot("u1", "c1", "s1", 1, 11, 100, "2026-01-31T22:00:00Z")));
        Path janDay = service.dayFile(LocalDate.of(2026, 1, 31));

        assertThatThrownBy(() -> service.finalizeMonth(YearMonth.of(2026, 1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated 7z failure");
        assertThat(janDay).isRegularFile();
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).doesNotExist();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).hasSize(1);
    }

    @Test
    void finalizeContinuesAfterSingleMonthFailure() {
        MutableClock clock = new MutableClock(Instant.parse("2026-02-28T23:00:00Z"));
        MetadataArchiveProperties properties = properties();
        SevenZipArchiver failing = new SevenZipArchiver(properties) {
            @Override
            public void compress(Path sourceFile, Path archiveFile) {
                if (sourceFile.getFileName().toString().startsWith("2026-01")) {
                    throw new IllegalStateException("simulated jan failure");
                }
                super.compress(sourceFile, archiveFile);
            }
        };
        service = new MetadataArchiveService(incarnationId -> List.of(), properties, clock, failing);
        clock.set(Instant.parse("2026-01-15T00:00:00Z"));
        service.recordDeletion(List.of(slot("u1", "c1", "jan", 1, 11, 100, "2026-01-15T00:00:00Z")));
        clock.set(Instant.parse("2026-02-15T00:00:00Z"));
        service.recordDeletion(List.of(slot("u1", "c2", "feb", 1, 12, 100, "2026-02-15T00:00:00Z")));

        assertThat(service.finalizeCompletedMonths(Instant.parse("2026-03-01T00:00:00Z"))).isEqualTo(1);
        assertThat(service.tierOf(YearMonth.of(2026, 1))).isEqualTo(MetadataArchiveService.Tier.HOT);
        assertThat(service.tierOf(YearMonth.of(2026, 2))).isEqualTo(MetadataArchiveService.Tier.COLD);
    }

    @Test
    void purgeIdentityRemovesRecordsFromHotAndColdArchives() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z"),
                slot("u2", "c1", "s1", 1, 12, 100, "2026-01-15T09:00:00Z"),
                slot("u1", "c2", "s1", 1, 13, 100, "2026-01-15T09:00:00Z")));
        service.finalizeMonth(YearMonth.of(2026, 1));
        service.recordDeletion(List.of(
                slot("u1", "c1", "hot", 1, 14, 100, "2026-01-15T09:30:00Z"),
                slot("u2", "c1", "hot", 1, 15, 100, "2026-01-15T09:30:00Z")));

        assertThat(service.purgeIdentity("u1", "c1")).isTrue();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).isEmpty();
        assertThat(service.findArchived("u1", "c1", "hot", null, 10)).isEmpty();
        assertThat(service.findArchived("u2", "c1", "s1", null, 10)).hasSize(1);
        assertThat(service.findArchived("u2", "c1", "hot", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c2", "s1", null, 10)).hasSize(1);
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).isRegularFile();
    }

    @Test
    void purgeIdentityDeletesColdArchiveWhenNoRecordsRemain() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z")));
        service.finalizeMonth(YearMonth.of(2026, 1));

        assertThat(service.purgeIdentity("u1", "c1")).isTrue();
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).doesNotExist();
        assertThat(service.cacheFile(YearMonth.of(2026, 1))).doesNotExist();
        assertThat(service.tierOf(YearMonth.of(2026, 1))).isEqualTo(MetadataArchiveService.Tier.ABSENT);
    }

    @Test
    void purgeIdentityWithoutArchiveDirectoryIsNoopAndCreatesNothing() {
        MetadataArchiveProperties properties = properties();
        Path absentRoot = tempDir.resolve("never-enabled");
        properties.setDirectory(absentRoot.toString());
        properties.setEnabled(false);
        service = new MetadataArchiveService(incarnationId -> List.of(), properties,
                new MutableClock(Instant.parse("2026-01-15T10:00:00Z")),
                new SevenZipArchiver(properties));

        assertThat(service.purgeIdentity("u1", "c1")).isFalse();
        assertThat(absentRoot).doesNotExist();
    }

    @Test
    void purgeIdentityDeletesHotFileWithIncompleteHeader() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z")));
        service.close();
        Path dayFile = service.dayFile(LocalDate.of(2026, 1, 15));
        Files.write(dayFile, new byte[] {1, 2, 3, 4, 5});

        assertThat(service.purgeIdentity("u1", "c1")).isTrue();
        assertThat(dayFile).doesNotExist();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).isEmpty();
    }

    @Test
    void purgeIdentityFiltersLegacyHotJournalAndRemovesTemporaryFiles() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z"),
                slot("u2", "c1", "s2", 1, 12, 100, "2026-01-15T09:30:00Z")));
        Path dayFile = service.dayFile(LocalDate.of(2026, 1, 15));
        service.close();
        writeLegacyJournal(dayFile, Instant.parse("2026-01-15T00:00:00Z").toEpochMilli(), List.of(
                slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z"),
                slot("u2", "c1", "s2", 1, 12, 100, "2026-01-15T09:30:00Z")));

        assertThat(service.purgeIdentity("u1", "c1")).isTrue();
        assertThat(service.findArchived("u1", "c1", "s1", null, 10)).isEmpty();
        assertThat(service.findArchived("u2", "c1", "s2", null, 10)).hasSize(1);
        try (var files = Files.walk(tempDir)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.endsWith(".purge"));
        }
    }

    @Test
    void purgeIdentityReturnsFalseWhenColdArchiveHasNoMatchingRecords() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(slot("u2", "c2", "s2", 1, 11, 100, "2026-01-15T09:00:00Z")));
        service.finalizeMonth(YearMonth.of(2026, 1));

        assertThat(service.purgeIdentity("u1", "c1")).isFalse();
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).isRegularFile();
        assertThat(service.findArchived("u2", "c2", "s2", null, 10)).hasSize(1);
    }

    @Test
    void pruneRemovesExpiredColdArchivesAndQuotaExcess() throws Exception {
        MetadataArchiveProperties properties = properties();
        properties.setRetentionDays(30);
        properties.setMaxBytes(1);
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = new MetadataArchiveService(incarnationId -> List.of(), properties, clock,
                new SevenZipArchiver(properties));
        service.recordDeletion(List.of(slot("u1", "c1", "jan", 1, 11, 100, "2026-01-15T09:00:00Z")));
        clock.set(Instant.parse("2026-02-15T10:00:00Z"));
        service.recordDeletion(List.of(slot("u1", "c1", "feb", 1, 12, 100, "2026-02-15T09:00:00Z")));
        service.finalizeCompletedMonths(Instant.parse("2026-03-01T00:00:00Z"));
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).isRegularFile();
        assertThat(service.coldArchivePath(YearMonth.of(2026, 2))).isRegularFile();

        assertThat(service.prune()).isGreaterThanOrEqualTo(2);
        assertThat(service.coldArchivePath(YearMonth.of(2026, 1))).doesNotExist();
        assertThat(service.coldArchivePath(YearMonth.of(2026, 2))).doesNotExist();
    }

    @Test
    void cacheIsInvalidatedAfterFinalizeReplacesArchive() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        service.recordDeletion(List.of(slot("u1", "c1", "first", 1, 11, 100, "2026-01-15T09:00:00Z")));
        service.finalizeMonth(YearMonth.of(2026, 1));
        assertThat(service.findArchived("u1", "c1", "first", null, 10)).hasSize(1);
        assertThat(service.cacheFile(YearMonth.of(2026, 1))).isRegularFile();

        service.recordDeletion(List.of(slot("u1", "c1", "second", 1, 12, 100, "2026-01-15T09:30:00Z")));
        service.finalizeMonth(YearMonth.of(2026, 1));
        assertThat(service.findArchived("u1", "c1", "first", null, 10)).hasSize(1);
        assertThat(service.findArchived("u1", "c1", "second", null, 10)).hasSize(1);
    }

    @Test
    void tierTracksHotColdAndAbsent() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-15T10:00:00Z"));
        service = newService(clock, new AtomicReference<>(List.of()), null);
        YearMonth january = YearMonth.of(2026, 1);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.ABSENT);
        service.recordDeletion(List.of(slot("u1", "c1", "s1", 1, 11, 100, "2026-01-15T09:00:00Z")));
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.HOT);
        service.finalizeMonth(january);
        assertThat(service.tierOf(january)).isEqualTo(MetadataArchiveService.Tier.COLD);
    }

    private MetadataArchiveProperties properties() {
        MetadataArchiveProperties properties = new MetadataArchiveProperties();
        properties.setDirectory(tempDir.toString());
        properties.setColdCacheMonths(2);
        return properties;
    }

    private MetadataArchiveService newService(MutableClock clock,
            AtomicReference<List<ArchivedSlotMetadata>> source, SevenZipArchiver archiver) {
        MetadataArchiveProperties properties = properties();
        return new MetadataArchiveService(incarnationId -> source.get(), properties, clock,
                archiver == null ? new SevenZipArchiver(properties) : archiver);
    }

    private static ArchivedSlotMetadata slot(String userId, String cid, String sid,
            long version, long incarnation, long size, String updatedAt) {
        return new ArchivedSlotMetadata(userId, cid, sid, version, incarnation, size,
                Instant.parse(updatedAt));
    }

    private static void writeLegacyJournal(Path file, long base, List<ArchivedSlotMetadata> slots)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeLong(base);
            for (ArchivedSlotMetadata slot : slots) {
                byte[] payload = MetadataJournalFormat.encodePayload(base, List.of(slot));
                out.writeByte(0);
                out.writeInt((int) (slot.updatedAt().toEpochMilli() - base));
                out.writeInt(payload.length);
                out.write(payload);
            }
        }
        Files.write(file, bytes.toByteArray());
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
