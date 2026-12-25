package top.bcw2.slotsync.metadata;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;

/// 追加写删除事件日志。
///
/// 每次记录都写完整 payload（不做「与上一条相同」的去重）；删除事件不能因为内容相同被丢弃。
/// 打开已有文件时用流式扫描校验文件头/记录并定位最后一个完整记录的边界：
/// - 文件头完整但尾部有崩溃残片：截断到最后一条完整记录；
/// - 文件头版本/魔数错误、校验和错误：抛异常，不静默清空。
public final class MetadataJournalWriter implements Closeable {

    private final Path file;
    private final FileChannel channel;
    private final long baseEpochMillis;

    private MetadataJournalWriter(Path file, FileChannel channel, long baseEpochMillis) {
        this.file = file;
        this.channel = channel;
        this.baseEpochMillis = baseEpochMillis;
    }

    public static MetadataJournalWriter openForAppend(Path file, long expectedBaseEpochMillis) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        long existingSize = Files.exists(file) ? Files.size(file) : 0L;
        long baseEpochMillis = expectedBaseEpochMillis;

        if (existingSize > 0) {
            if (existingSize >= MetadataJournalFormat.LEGACY_HEADER_BYTES
                    && MetadataJournalFormat.isLegacyFormat(file)) {
                // 旧版快照日志不支持追加 v2 记录：先原样重写为 v2，再继续追加。
                upgradeLegacyFile(file, expectedBaseEpochMillis);
            } else if (existingSize < MetadataJournalFormat.HEADER_BYTES) {
                // 只有写了一半的 v2 文件头：视为创建中断，清空重建。
                truncate(file, 0);
            } else {
                MetadataJournalFormat.ScanResult scan =
                        MetadataJournalFormat.scan(file, true, sample -> { });
                if (scan.baseEpochMillis() != expectedBaseEpochMillis) {
                    throw new IllegalStateException("metadata journal " + file + " has base "
                            + scan.baseEpochMillis() + ", expected " + expectedBaseEpochMillis);
                }
                baseEpochMillis = scan.baseEpochMillis();
                if (scan.validBytes() < existingSize) {
                    truncate(file, scan.validBytes());
                }
            }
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
        return new MetadataJournalWriter(file, channel, baseEpochMillis);
    }

    private static void upgradeLegacyFile(Path file, long expectedBaseEpochMillis) throws IOException {
        MetadataJournalFormat.ScanResult scan = MetadataJournalFormat.scan(file, true, sample -> { });
        if (scan.baseEpochMillis() != expectedBaseEpochMillis) {
            throw new IllegalStateException("metadata journal " + file + " has base "
                    + scan.baseEpochMillis() + ", expected " + expectedBaseEpochMillis);
        }
        Path temp = file.resolveSibling(file.getFileName() + ".v2.tmp");
        try {
            try (MetadataJournalWriter writer = create(temp, expectedBaseEpochMillis)) {
                MetadataJournalFormat.scan(file, true, sample -> {
                    try {
                        writer.append(sample.sampledAtMillis(), sample.slots());
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                });
            }
            moveReplacing(temp, file);
        } catch (UncheckedIOException ex) {
            throw ex.getCause();
        } finally {
            Files.deleteIfExists(temp);
        }
    }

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
        return new MetadataJournalWriter(file, channel, baseEpochMillis);
    }

    /// 追加一条删除事件；时间可以是任意 epoch 毫秒（使用有符号 offset）。
    public void append(long archivedAtMillis, List<ArchivedSlotMetadata> slots) throws IOException {
        Objects.requireNonNull(slots, "slots");
        byte[] record = MetadataJournalFormat.encodeSample(baseEpochMillis, archivedAtMillis, List.copyOf(slots));
        writeFully(channel, ByteBuffer.wrap(record));
        // 归档事件由 GC 提交后的 outbox 消费者写入；落盘成功后才删除 outbox 事件。
        channel.force(true);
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

    private static void moveReplacing(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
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
