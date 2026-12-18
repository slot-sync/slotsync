package top.bcw2.slotsync.metadata;

import static org.assertj.core.api.Assertions.assertThat;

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
    void writerWritesRelativeTimestampsAndFirstByteFlags() throws IOException {
        Path file = tempDir.resolve("day.bin");
        ArchivedSlotMetadata first = slot("u1", "c1", "s1", 1, 10, 100, BASE - 3_000);
        ArchivedSlotMetadata second = slot("u1", "c1", "s2", 2, 11, 200, BASE + 4_000);
        List<ArchivedSlotMetadata> slots = List.of(first, second);
        List<ArchivedSlotMetadata> changed = List.of(first, slot("u1", "c1", "s2", 3, 11, 200, BASE + 9_000));

        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, slots);
            writer.append(BASE + 10_000, slots);
            writer.append(BASE + 15_000, changed);
        }

        byte[] bytes = Files.readAllBytes(file);
        assertThat(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getLong()).isEqualTo(BASE);
        assertThat(flags(bytes)).containsExactly(0, 1, 0);

        MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(file);
        assertThat(journal.baseEpochMillis()).isEqualTo(BASE);
        assertThat(journal.validBytes()).isEqualTo(bytes.length);
        assertThat(journal.samples()).hasSize(3);
        assertThat(journal.samples().get(0).sampledAtMillis()).isEqualTo(BASE + 5_000);
        assertThat(journal.samples().get(0).slots()).containsExactly(first, second);
        assertThat(journal.samples().get(1).sampledAtMillis()).isEqualTo(BASE + 10_000);
        assertThat(journal.samples().get(1).slots()).isEqualTo(slots);
        assertThat(journal.samples().get(2).sampledAtMillis()).isEqualTo(BASE + 15_000);
        assertThat(journal.samples().get(2).slots()).isEqualTo(changed);
        assertThat(journal.samples().get(2).slots().get(1).updatedAt())
                .isEqualTo(Instant.ofEpochMilli(BASE + 9_000));
    }

    @Test
    void readerIgnoresTruncatedTailAndWriterTruncatesItBeforeAppending() throws IOException {
        Path file = tempDir.resolve("day.bin");
        List<ArchivedSlotMetadata> slots = List.of(slot("u1", "c1", "s1", 1, 10, 100, BASE));
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, slots);
        }
        long completeSize = Files.size(file);
        Files.write(file, new byte[] {0, 0, 0, 0, 1, 2, 3}, StandardOpenOption.APPEND);

        MetadataJournalFormat.Journal truncated = MetadataJournalFormat.read(file);
        assertThat(truncated.samples()).hasSize(1);
        assertThat(truncated.validBytes()).isEqualTo((int) completeSize);

        try (MetadataJournalWriter writer = MetadataJournalWriter.openForAppend(file, BASE)) {
            assertThat(writer.lastSlots()).isEqualTo(slots);
            // 与恢复出的上一条相同：应写 flag=1。
            writer.append(BASE + 10_000, slots);
        }
        MetadataJournalFormat.Journal repaired = MetadataJournalFormat.read(file);
        assertThat(repaired.validBytes()).isEqualTo((int) Files.size(file));
        assertThat(repaired.samples()).hasSize(2);
        assertThat(flags(Files.readAllBytes(file))).containsExactly(0, 1);
    }

    @Test
    void unchangedFlagWithoutPreviousRecordStopsParsing() throws IOException {
        Path file = tempDir.resolve("broken.bin");
        byte[] header = MetadataJournalFormat.encodeHeader(BASE);
        byte[] unchanged = MetadataJournalFormat.encodeSample(BASE, BASE + 5_000, List.of(), true);
        byte[] bytes = new byte[header.length + unchanged.length];
        System.arraycopy(header, 0, bytes, 0, header.length);
        System.arraycopy(unchanged, 0, bytes, header.length, unchanged.length);
        Files.write(file, bytes);

        MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(file);
        assertThat(journal.samples()).isEmpty();
        assertThat(journal.validBytes()).isEqualTo(MetadataJournalFormat.HEADER_BYTES);
    }

    @Test
    void emptySnapshotIsEncodedAsZeroSlotPayload() throws IOException {
        Path file = tempDir.resolve("empty.bin");
        try (MetadataJournalWriter writer = MetadataJournalWriter.create(file, BASE)) {
            writer.append(BASE + 5_000, List.of());
            writer.append(BASE + 10_000, List.of());
        }
        MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(file);
        assertThat(journal.samples()).hasSize(2);
        assertThat(journal.samples().get(0).slots()).isEmpty();
        assertThat(flags(Files.readAllBytes(file))).containsExactly(0, 1);
    }

    private static ArchivedSlotMetadata slot(String userId, String cid, String sid,
            long version, long incarnation, long size, long updatedAtMillis) {
        return new ArchivedSlotMetadata(userId, cid, sid, version, incarnation, size,
                Instant.ofEpochMilli(updatedAtMillis));
    }

    /// 仅解析记录首字节与长度，独立验证 flag 布局。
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
}
