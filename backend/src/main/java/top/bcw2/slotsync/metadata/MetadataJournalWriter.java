package top.bcw2.slotsync.metadata;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;

/// 追加写元数据日志；自己决定每条记录的 flag（首字节）。
///
/// - 每次 [append] 都把新的 slot 列表与上一条记录比较：
///   相同 -> 写 flag=1 且不写 payload；不同 -> 写 flag=0 并写完整 payload。
/// - 打开已有日文件时先解码出最后一条记录，以便跨进程重启后仍能正确去重；
///   如果文件尾部有不完整记录，先截断到最后一个完整记录的边界再继续追加。
/// - 第一条记录没有「上一条」，因此一定是 flag=0。
public final class MetadataJournalWriter implements Closeable {

    private final Path file;
    private final FileChannel channel;
    private final long baseEpochMillis;
    private List<ArchivedSlotMetadata> lastSlots;

    private MetadataJournalWriter(Path file, FileChannel channel, long baseEpochMillis,
            List<ArchivedSlotMetadata> lastSlots) {
        this.file = file;
        this.channel = channel;
        this.baseEpochMillis = baseEpochMillis;
        this.lastSlots = lastSlots;
    }

    /// 打开（或新建）日志用于追加，基准时间由调用方给出（日文件是当天 0 点，月文件是当月 1 日 0 点）。
    public static MetadataJournalWriter openForAppend(Path file, long expectedBaseEpochMillis) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());

        long existingSize = Files.exists(file) ? Files.size(file) : 0L;
        long baseEpochMillis = expectedBaseEpochMillis;
        List<ArchivedSlotMetadata> lastSlots = null;
        boolean hasValidHeader = false;

        if (existingSize >= MetadataJournalFormat.HEADER_BYTES) {
            MetadataJournalFormat.Journal journal = MetadataJournalFormat.read(file);
            if (journal.validBytes() >= MetadataJournalFormat.HEADER_BYTES) {
                if (journal.baseEpochMillis() != expectedBaseEpochMillis) {
                    throw new IllegalStateException("metadata journal " + file + " has base "
                            + journal.baseEpochMillis() + ", expected " + expectedBaseEpochMillis);
                }
                baseEpochMillis = journal.baseEpochMillis();
                hasValidHeader = true;
                if (!journal.samples().isEmpty()) {
                    lastSlots = journal.samples().getLast().slots();
                }
                if (journal.validBytes() < existingSize) {
                    truncate(file, journal.validBytes());
                }
            }
        }

        if (!hasValidHeader && existingSize > 0) {
            // 文件只有半截文件头或垃圾内容：清空后重写文件头。
            truncate(file, 0);
        }

        FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.size() == 0) {
                writeFully(channel, ByteBuffer.wrap(MetadataJournalFormat.encodeHeader(baseEpochMillis)));
            }
            channel.position(channel.size());
        } catch (IOException ex) {
            channel.close();
            throw ex;
        }
        return new MetadataJournalWriter(file, channel, baseEpochMillis, lastSlots);
    }

    /// 新建（覆盖）日志并写入文件头。
    public static MetadataJournalWriter create(Path file, long baseEpochMillis) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            writeFully(channel, ByteBuffer.wrap(MetadataJournalFormat.encodeHeader(baseEpochMillis)));
        } catch (IOException ex) {
            channel.close();
            throw ex;
        }
        return new MetadataJournalWriter(file, channel, baseEpochMillis, null);
    }

    /// 追加一次采样。`slots` 应与上一条记录的列表同序（[MetadataSnapshot] 保证有序）。
    public void append(long sampledAtMillis, List<ArchivedSlotMetadata> slots) throws IOException {
        Objects.requireNonNull(slots, "slots");
        List<ArchivedSlotMetadata> immutableSlots = List.copyOf(slots);
        boolean unchanged = lastSlots != null && lastSlots.equals(immutableSlots);
        byte[] record = MetadataJournalFormat.encodeSample(
                baseEpochMillis, sampledAtMillis, immutableSlots, unchanged);
        writeFully(channel, ByteBuffer.wrap(record));
        lastSlots = immutableSlots;
    }

    /// 上一条记录的 slot 列表；还没有记录时为 null。
    public List<ArchivedSlotMetadata> lastSlots() {
        return lastSlots;
    }

    public long baseEpochMillis() {
        return baseEpochMillis;
    }

    public Path file() {
        return file;
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void truncate(Path file, long size) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size);
        }
    }

    @Override
    public void close() throws IOException {
        try {
            channel.force(true);
        } finally {
            channel.close();
        }
    }
}
