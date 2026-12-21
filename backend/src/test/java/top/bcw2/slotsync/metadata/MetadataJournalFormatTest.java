package top.bcw2.slotsync.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetadataJournalFormatTest {

    private static final long BASE = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();

    @TempDir
    Path tempDir;

    @Test
    void writerWritesSignedRelativeTimestampsAndChecksums() throws IOException {
        Path file = tempDir.resolve("day.bin");
        ArchivedSlotMetadata first = slot("u1", "c1", "s1", 1, 10, 100, BASE - 3_000);
        ArchivedSlotMetadata second = slot("u1", "c1", "s2", 2, 11, 200, BASE + 4_000);
        List<ArchivedSlotMetadata> slots = List.of(first, second);

        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, slots);
            writer.append(BASE - 2_000, slots);
            writer.append(BASE + 10_000, slots);
        }

        byte[] bytes = Files.readAllBytes(file);
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        assertThat(new String(bytes, 0, 4)).isEqualTo("SSMA");
        assertThat(header.getShort(4)).isEqualTo((short) 2);
        assertThat(header.getLong(8)).isEqualTo(BASE);

        MetadataJournalFormat.ScanResult result = MetadataJournalFormat.scan(file, false, sample -> { });
        assertThat(result.baseEpochMillis()).isEqualTo(BASE);
        assertThat(result.records()).isEqualTo(3);
        assertThat(result.validBytes()).isEqualTo(bytes.length);
        assertThat(result.complete()).isTrue();

        List<MetadataJournalFormat.Sample> samples = new ArrayList<>();
        MetadataJournalFormat.scan(file, false, samples::add);
        assertThat(samples).hasSize(3);
        assertThat(samples.get(0).sampledAtMillis()).isEqualTo(BASE + 5_000);
        assertThat(samples.get(0).slots()).containsExactly(first, second);
        assertThat(samples.get(1).sampledAtMillis()).isEqualTo(BASE - 2_000);
        assertThat(samples.get(1).slots()).isEqualTo(slots);
        assertThat(samples.get(2).slots().get(1).updatedAt())
                .isEqualTo(Instant.ofEpochMilli(BASE + 4_000));
    }

    @Test
    void readerIgnoresTruncatedTailAndWriterTruncatesItBeforeAppending() throws IOException {
        Path file = tempDir.resolve("day.bin");
        List<ArchivedSlotMetadata> slots = List.of(slot("u1", "c1", "s1", 1, 10, 100, BASE));
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, slots);
        }
        long completeSize = Files.size(file);
        Files.write(file, new byte[] {1, 0, 0, 0, 2, 3, 4, 5, 6}, StandardOpenOption.APPEND);

        MetadataJournalFormat.ScanResult truncated = MetadataJournalFormat.scan(file, true, sample -> { });
        assertThat(truncated.records()).isEqualTo(1);
        assertThat(truncated.validBytes()).isEqualTo((int) completeSize);
        assertThat(truncated.complete()).isFalse();
        assertThatThrownBy(() -> MetadataJournalFormat.scan(file, false, sample -> { }))
                .isInstanceOf(CorruptMetadataArchiveException.class);

        try (MetadataJournalWriter writer = MetadataJournalWriter.openForAppend(file, BASE)) {
            writer.append(BASE + 10_000, slots);
        }
        MetadataJournalFormat.ScanResult repaired = MetadataJournalFormat.scan(file, false, sample -> { });
        assertThat(repaired.validBytes()).isEqualTo((int) Files.size(file));
        assertThat(repaired.records()).isEqualTo(2);
        assertThat(repaired.complete()).isTrue();
    }

    @Test
    void checksumCorruptionInCompleteRecordIsRejected() throws IOException {
        Path file = tempDir.resolve("corrupt.bin");
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, List.of(slot("u1", "c1", "s1", 1, 10, 100, BASE)));
            writer.append(BASE + 10_000, List.of(slot("u1", "c1", "s2", 1, 10, 100, BASE)));
        }
        byte[] bytes = Files.readAllBytes(file);
        // 第二条记录 payload 内一个字节翻转，CRC 不再匹配。
        bytes[bytes.length - 5] ^= 0x01;
        Files.write(file, bytes);

        assertThatThrownBy(() -> MetadataJournalFormat.scan(file, false, sample -> { }))
                .isInstanceOf(CorruptMetadataArchiveException.class);
    }

    @Test
    void headerTruncationIsToleratedOnlyDuringRepair() throws IOException {
        Path file = tempDir.resolve("header.bin");
        Files.write(file, new byte[] {'S', 'S', 'M', 'A', 0, 2});

        MetadataJournalFormat.ScanResult result = MetadataJournalFormat.scan(file, true, sample -> { });
        assertThat(result.records()).isZero();
        assertThat(result.validBytes()).isZero();
        assertThat(result.complete()).isFalse();

        try (MetadataJournalWriter writer = MetadataJournalWriter.openForAppend(file, BASE)) {
            writer.append(BASE + 1_000, List.of());
        }
        assertThat(MetadataJournalFormat.scan(file, false, sample -> { }).records()).isEqualTo(1);
    }

    @Test
    void unsupportedVersionIsRejected() throws IOException {
        Path file = tempDir.resolve("version.bin");
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE, List.of());
        }
        byte[] bytes = Files.readAllBytes(file);
        bytes[5] = 1;
        Files.write(file, bytes);

        assertThatThrownBy(() -> MetadataJournalFormat.scan(file, true, sample -> { }))
                .isInstanceOf(CorruptMetadataArchiveException.class);
    }

    @Test
    void emptySnapshotBatchIsPreservedAsRecord() throws IOException {
        Path file = tempDir.resolve("empty.bin");
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, List.of());
            writer.append(BASE + 10_000, List.of());
        }
        List<MetadataJournalFormat.Sample> samples = new ArrayList<>();
        MetadataJournalFormat.scan(file, false, samples::add);
        assertThat(samples).hasSize(2);
        assertThat(samples.get(0).slots()).isEmpty();
    }

    @Test
    void readsLegacySnapshotJournalAndUpgradesItBeforeAppending() throws IOException {
        Path file = tempDir.resolve("legacy.bin");
        ArchivedSlotMetadata first = slot("u1", "c1", "s1", 1, 10, 100, BASE - 1_000);
        ArchivedSlotMetadata second = slot("u1", "c1", "s2", 2, 11, 200, BASE + 2_000);
        byte[] payload = MetadataJournalFormat.encodePayload(BASE, List.of(first));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeLong(BASE);
            // v1: flag 0 = full payload, flag 1 = reuse previous slot list.
            out.writeByte(0);
            out.writeInt(5_000);
            out.writeInt(payload.length);
            out.write(payload);
            out.writeByte(1);
            out.writeInt(6_000);
            // Incomplete trailing record must remain tolerated for repair.
            out.writeByte(0);
        }
        Files.write(file, bytes.toByteArray());

        assertThat(MetadataJournalFormat.isLegacyFormat(file)).isTrue();
        List<MetadataJournalFormat.Sample> legacySamples = new ArrayList<>();
        MetadataJournalFormat.ScanResult legacy =
                MetadataJournalFormat.scan(file, true, legacySamples::add);
        assertThat(legacy.baseEpochMillis()).isEqualTo(BASE);
        assertThat(legacy.records()).isEqualTo(2);
        assertThat(legacy.complete()).isFalse();
        assertThat(legacySamples.get(0).sampledAtMillis()).isEqualTo(BASE + 5_000);
        assertThat(legacySamples.get(0).slots()).containsExactly(first);
        assertThat(legacySamples.get(1).sampledAtMillis()).isEqualTo(BASE + 6_000);
        assertThat(legacySamples.get(1).slots()).containsExactly(first);

        try (MetadataJournalWriter writer = MetadataJournalWriter.openForAppend(file, BASE)) {
            writer.append(BASE + 7_000, List.of(second));
        }

        assertThat(MetadataJournalFormat.isLegacyFormat(file)).isFalse();
        List<MetadataJournalFormat.Sample> upgraded = new ArrayList<>();
        MetadataJournalFormat.ScanResult result =
                MetadataJournalFormat.scan(file, false, upgraded::add);
        assertThat(result.records()).isEqualTo(3);
        assertThat(result.complete()).isTrue();
        assertThat(upgraded).extracting(MetadataJournalFormat.Sample::sampledAtMillis)
                .containsExactly(BASE + 5_000, BASE + 6_000, BASE + 7_000);
        assertThat(upgraded.get(1).slots()).containsExactly(first);
        assertThat(upgraded.get(2).slots()).containsExactly(second);
    }

    private static ArchivedSlotMetadata slot(String userId, String cid, String sid,
            long version, long incarnation, long size, long updatedAtMillis) {
        return new ArchivedSlotMetadata(userId, cid, sid, version, incarnation, size,
                Instant.ofEpochMilli(updatedAtMillis));
    }
}
