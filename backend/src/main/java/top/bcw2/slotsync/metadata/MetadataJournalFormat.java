package top.bcw2.slotsync.metadata;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/// 元数据归档日志（v2）的二进制格式与流式读取逻辑。
///
/// 归档记录的是 **GC 实际删除的 slot 元数据**（删除事件日志），不是周期性的全量快照。
///
/// ```text
/// 文件头（16 字节，大端）:
///   byte[4] "SSMA" | uint16 version=2 | uint16 reserved=0 | int64 baseEpochMillis
///
/// 记录（首尾相接）:
///   uint8   type=1                删除事件批次
///   int64   archivedAtOffset      archivedAt - baseEpochMillis，有符号（时钟回拨也合法）
///   uint32  payloadLength
///   byte[payloadLength] payload
///   uint32  crc32c(type + offset + payloadLength + payload)
///
/// payload:
///   uint32 slotCount
///   slot:
///     uint16 userIdLength + UTF-8 userId
///     uint16 cidLength    + UTF-8 cid
///     uint16 sidLength    + UTF-8 sid
///     int64 version, int64 incarnation, int64 size
///     int64 updatedAtOffset    updated_at - baseEpochMillis（有符号）
/// ```
///
/// 文件头错误、未知版本、校验和错误、payload 结构错误都会抛出
/// [CorruptMetadataArchiveException]，不会被静默当作 EOF。只有最后一条记录写到一半
/// （崩溃残片）在 `allowIncompleteTail=true` 时会被忽略，有效字节数之前的记录才可信。
public final class MetadataJournalFormat {

    public static final byte[] MAGIC = {'S', 'S', 'M', 'A'};
    public static final int VERSION = 2;
    public static final int HEADER_BYTES = 4 + Short.BYTES + Short.BYTES + Long.BYTES; // 16
    /// 旧版（v1）日志只有 8 字节的 baseEpochMillis 头，没有魔数/版本与校验和。
    public static final int LEGACY_HEADER_BYTES = Long.BYTES; // 8
    public static final int TYPE_DELETION = 1;
    public static final int MAX_PAYLOAD_BYTES = 64 * 1024 * 1024;
    private static final int MIN_SLOT_BYTES = 3 * Short.BYTES + 4 * Long.BYTES;
    private static final int RECORD_PREFIX_BYTES = 1 + Long.BYTES + Integer.BYTES;
    private static final long MAX_LEGACY_BASE_EPOCH_MILLIS = 253402300799999L; // 9999-12-31T23:59:59.999Z

    private MetadataJournalFormat() {
    }

    /// 一条删除事件：归档时间与该次删除的 slot 元数据。
    public record Sample(long sampledAtMillis, List<ArchivedSlotMetadata> slots) {
        public Sample {
            slots = List.copyOf(Objects.requireNonNull(slots, "slots"));
        }
    }

    /// 一个日志文件的解码结果。
    public record Journal(long baseEpochMillis, List<Sample> samples, long validBytes) {
    }

    /// 流式扫描结果。
    public record ScanResult(long baseEpochMillis, long validBytes, int records, boolean complete) {
    }

    public static byte[] encodeHeader(long baseEpochMillis) {
        return ByteBuffer.allocate(HEADER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC)
                .putShort((short) VERSION)
                .putShort((short) 0)
                .putLong(baseEpochMillis)
                .array();
    }

    /// 编码一条完整的删除事件记录；offset 为有符号 int64，允许采样时间早于文件基准时间。
    public static byte[] encodeSample(long baseEpochMillis, long sampledAtMillis,
            List<ArchivedSlotMetadata> slots) {
        long offset = Math.subtractExact(sampledAtMillis, baseEpochMillis);
        byte[] payload = encodePayload(baseEpochMillis, slots);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("metadata payload too large: " + payload.length);
        }
        ByteBuffer record = ByteBuffer.allocate(RECORD_PREFIX_BYTES + payload.length + Integer.BYTES)
                .order(ByteOrder.BIG_ENDIAN);
        record.put((byte) TYPE_DELETION);
        record.putLong(offset);
        record.putInt(payload.length);
        record.put(payload);
        CRC32C crc = new CRC32C();
        crc.update(record.array(), 0, RECORD_PREFIX_BYTES + payload.length);
        record.putInt((int) crc.getValue());
        return record.array();
    }

    public static byte[] encodePayload(long baseEpochMillis, List<ArchivedSlotMetadata> slots) {
        Objects.requireNonNull(slots, "slots");
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                DataOutputStream data = new DataOutputStream(out)) {
            data.writeInt(slots.size());
            for (ArchivedSlotMetadata slot : slots) {
                writeString(data, slot.userId());
                writeString(data, slot.cid());
                writeString(data, slot.sid());
                data.writeLong(slot.version());
                data.writeLong(slot.incarnation());
                data.writeLong(slot.size());
                data.writeLong(Math.subtractExact(slot.updatedAt().toEpochMilli(), baseEpochMillis));
            }
            data.flush();
            return out.toByteArray();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /// 流式读取日志；不把整个文件读入内存。
    ///
    /// @param allowIncompleteTail 是否容忍最后一条记录写到一半；冷归档应传 false
    public static ScanResult scan(Path file, boolean allowIncompleteTail, Consumer<Sample> consumer) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(consumer, "consumer");
        try (CountingInputStream counting = new CountingInputStream(
                new BufferedInputStream(Files.newInputStream(file)))) {
            byte[] prefix = counting.readNBytes(MAGIC.length);
            if (prefix.length < MAGIC.length) {
                if (allowIncompleteTail) {
                    return new ScanResult(0L, 0L, 0, false);
                }
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": incomplete header (" + prefix.length + " bytes)");
            }
            if (Arrays.equals(prefix, MAGIC)) {
                return scanV2(counting, file, allowIncompleteTail, consumer);
            }
            return scanLegacy(counting, file, prefix, allowIncompleteTail, consumer);
        } catch (CorruptMetadataArchiveException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new UncheckedIOException("unable to read metadata journal " + file, ex);
        }
    }

    private static ScanResult scanV2(CountingInputStream counting, Path file, boolean allowIncompleteTail,
            Consumer<Sample> consumer) throws IOException {
        byte[] rest = counting.readNBytes(HEADER_BYTES - MAGIC.length);
        if (rest.length < HEADER_BYTES - MAGIC.length) {
            if (allowIncompleteTail) {
                return new ScanResult(0L, 0L, 0, false);
            }
            throw new CorruptMetadataArchiveException(
                    "metadata archive " + file + ": incomplete header ("
                            + (MAGIC.length + rest.length) + " bytes)");
        }
        ByteBuffer headerBuffer = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
                .put(MAGIC).put(rest);
        headerBuffer.flip();
        headerBuffer.position(MAGIC.length);
        int version = Short.toUnsignedInt(headerBuffer.getShort());
        if (version != VERSION) {
            throw new CorruptMetadataArchiveException(
                    "metadata archive " + file + ": unsupported version " + version);
        }
        headerBuffer.getShort(); // reserved
        long baseEpochMillis = headerBuffer.getLong();
        long validBytes = HEADER_BYTES;
        int records = 0;
        boolean complete = true;

        while (true) {
            int type = counting.read();
            if (type < 0) {
                break;
            }
            byte[] recordRest = counting.readNBytes(Long.BYTES + Integer.BYTES);
            if (recordRest.length < Long.BYTES + Integer.BYTES) {
                if (allowIncompleteTail) {
                    complete = false;
                    break;
                }
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": truncated record prefix");
            }
            if (type != TYPE_DELETION) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": unknown record type " + type);
            }
            ByteBuffer prefixBuffer = ByteBuffer.wrap(recordRest).order(ByteOrder.BIG_ENDIAN);
            long offset = prefixBuffer.getLong();
            int payloadLength = prefixBuffer.getInt();
            if (payloadLength < 0 || payloadLength > MAX_PAYLOAD_BYTES) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": invalid payload length " + payloadLength);
            }
            byte[] payloadBytes = counting.readNBytes(payloadLength);
            if (payloadBytes.length < payloadLength) {
                if (allowIncompleteTail) {
                    complete = false;
                    break;
                }
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": truncated payload");
            }
            byte[] crcBytes = counting.readNBytes(Integer.BYTES);
            if (crcBytes.length < Integer.BYTES) {
                if (allowIncompleteTail) {
                    complete = false;
                    break;
                }
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": truncated checksum");
            }
            CRC32C crc = new CRC32C();
            crc.update((byte) type);
            crc.update(recordRest);
            crc.update(payloadBytes);
            int expected = ByteBuffer.wrap(crcBytes).order(ByteOrder.BIG_ENDIAN).getInt();
            if ((int) crc.getValue() != expected) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": checksum mismatch at record " + records);
            }
            List<ArchivedSlotMetadata> slots;
            try {
                slots = decodePayload(
                        ByteBuffer.wrap(payloadBytes).order(ByteOrder.BIG_ENDIAN), baseEpochMillis);
            } catch (RuntimeException ex) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": malformed payload at record " + records, ex);
            }
            long sampledAt;
            try {
                sampledAt = Math.addExact(baseEpochMillis, offset);
            } catch (ArithmeticException ex) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": timestamp overflow at record " + records, ex);
            }
            consumer.accept(new Sample(sampledAt, slots));
            records++;
            validBytes = counting.count();
        }
        return new ScanResult(baseEpochMillis, validBytes, records, complete);
    }

    /// 读取旧版（f8f44db 之前的 v1）日志：8 字节 base 头 + flag/offset(/payload) 记录。
    private static ScanResult scanLegacy(CountingInputStream counting, Path file, byte[] prefix,
            boolean allowIncompleteTail, Consumer<Sample> consumer) throws IOException {
        byte[] rest = counting.readNBytes(LEGACY_HEADER_BYTES - MAGIC.length);
        if (rest.length < LEGACY_HEADER_BYTES - MAGIC.length) {
            if (allowIncompleteTail) {
                return new ScanResult(0L, 0L, 0, false);
            }
            throw new CorruptMetadataArchiveException(
                    "metadata archive " + file + ": incomplete header ("
                            + (MAGIC.length + rest.length) + " bytes)");
        }
        long baseEpochMillis = ByteBuffer.allocate(LEGACY_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
                .put(prefix).put(rest).getLong(0);
        validateLegacyBase(file, baseEpochMillis);
        long validBytes = LEGACY_HEADER_BYTES;
        int records = 0;
        boolean complete = true;
        List<ArchivedSlotMetadata> previousSlots = null;

        while (true) {
            int flag = counting.read();
            if (flag < 0) {
                break;
            }
            byte[] offsetBytes = counting.readNBytes(Integer.BYTES);
            if (offsetBytes.length < Integer.BYTES) {
                if (allowIncompleteTail) {
                    complete = false;
                    break;
                }
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": truncated legacy record prefix");
            }
            if (flag != 0 && flag != 1) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": bad magic");
            }
            long offset = Integer.toUnsignedLong(
                    ByteBuffer.wrap(offsetBytes).order(ByteOrder.BIG_ENDIAN).getInt());
            List<ArchivedSlotMetadata> slots;
            if (flag == 1) {
                if (previousSlots == null) {
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": unchanged record without previous sample");
                }
                slots = previousSlots;
            } else {
                byte[] lengthBytes = counting.readNBytes(Integer.BYTES);
                if (lengthBytes.length < Integer.BYTES) {
                    if (allowIncompleteTail) {
                        complete = false;
                        break;
                    }
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": truncated legacy payload length");
                }
                int payloadLength = ByteBuffer.wrap(lengthBytes).order(ByteOrder.BIG_ENDIAN).getInt();
                if (payloadLength < 0 || payloadLength > MAX_PAYLOAD_BYTES) {
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": invalid payload length " + payloadLength);
                }
                byte[] payloadBytes = counting.readNBytes(payloadLength);
                if (payloadBytes.length < payloadLength) {
                    if (allowIncompleteTail) {
                        complete = false;
                        break;
                    }
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": truncated legacy payload");
                }
                try {
                    slots = decodePayload(
                            ByteBuffer.wrap(payloadBytes).order(ByteOrder.BIG_ENDIAN), baseEpochMillis);
                } catch (RuntimeException ex) {
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": malformed legacy payload at record "
                                    + records,
                            ex);
                }
            }
            long sampledAt;
            try {
                sampledAt = Math.addExact(baseEpochMillis, offset);
            } catch (ArithmeticException ex) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": timestamp overflow at record " + records, ex);
            }
            consumer.accept(new Sample(sampledAt, slots));
            previousSlots = slots;
            records++;
            validBytes = counting.count();
        }
        return new ScanResult(baseEpochMillis, validBytes, records, complete);
    }

    private static void validateLegacyBase(Path file, long baseEpochMillis) {
        if (baseEpochMillis < 0 || baseEpochMillis > MAX_LEGACY_BASE_EPOCH_MILLIS) {
            throw new CorruptMetadataArchiveException("metadata archive " + file + ": bad magic");
        }
    }

    /// 是否旧版 v1 文件（前 4 字节不是 v2 魔数）。
    public static boolean isLegacyFormat(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return !Arrays.equals(in.readNBytes(MAGIC.length), MAGIC);
        } catch (IOException ex) {
            throw new UncheckedIOException("unable to read metadata journal header " + file, ex);
        }
    }

    /// 读取整个文件（测试/小文件用）；仍使用流式解析，不调用 `readAllBytes`。
    public static Journal read(Path file) {
        List<Sample> samples = new ArrayList<>();
        ScanResult scan = scan(file, true, samples::add);
        return new Journal(scan.baseEpochMillis(), List.copyOf(samples), scan.validBytes());
    }

    /// 读取并校验文件头，返回基准时间。
    public static long readBaseEpochMillis(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] prefix = in.readNBytes(MAGIC.length);
            if (prefix.length < MAGIC.length) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": incomplete header");
            }
            if (Arrays.equals(prefix, MAGIC)) {
                byte[] rest = in.readNBytes(HEADER_BYTES - MAGIC.length);
                if (rest.length < HEADER_BYTES - MAGIC.length) {
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": incomplete header");
                }
                ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
                        .put(prefix).put(rest);
                buffer.flip();
                buffer.position(MAGIC.length);
                int version = Short.toUnsignedInt(buffer.getShort());
                if (version != VERSION) {
                    throw new CorruptMetadataArchiveException(
                            "metadata archive " + file + ": unsupported version " + version);
                }
                buffer.getShort();
                return buffer.getLong();
            }
            byte[] rest = in.readNBytes(LEGACY_HEADER_BYTES - MAGIC.length);
            if (rest.length < LEGACY_HEADER_BYTES - MAGIC.length) {
                throw new CorruptMetadataArchiveException(
                        "metadata archive " + file + ": incomplete header");
            }
            long baseEpochMillis = ByteBuffer.allocate(LEGACY_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
                    .put(prefix).put(rest).getLong(0);
            validateLegacyBase(file, baseEpochMillis);
            return baseEpochMillis;
        } catch (IOException ex) {
            throw new UncheckedIOException("unable to read metadata journal header " + file, ex);
        }
    }

    private static List<ArchivedSlotMetadata> decodePayload(ByteBuffer payload, long baseEpochMillis) {
        if (payload.remaining() < Integer.BYTES) {
            throw new IllegalArgumentException("payload too short for slot count");
        }
        long count = Integer.toUnsignedLong(payload.getInt());
        if (count > payload.remaining() / MIN_SLOT_BYTES) {
            throw new IllegalArgumentException("slot count exceeds payload: " + count);
        }
        List<ArchivedSlotMetadata> slots = new ArrayList<>((int) count);
        for (long i = 0; i < count; i++) {
            String userId = readString(payload);
            String cid = readString(payload);
            String sid = readString(payload);
            long version = payload.getLong();
            long incarnation = payload.getLong();
            long size = payload.getLong();
            long updatedAtOffset = payload.getLong();
            long updatedAtMillis = Math.addExact(baseEpochMillis, updatedAtOffset);
            slots.add(new ArchivedSlotMetadata(userId, cid, sid, version, incarnation, size,
                    Instant.ofEpochMilli(updatedAtMillis)));
        }
        if (payload.hasRemaining()) {
            throw new IllegalArgumentException("payload has " + payload.remaining() + " trailing bytes");
        }
        return List.copyOf(slots);
    }

    private static void writeString(DataOutputStream data, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > Short.MAX_VALUE * 2 + 1) {
            throw new IllegalArgumentException("string too long for uint16 length: " + value.length());
        }
        data.writeShort(bytes.length);
        data.write(bytes);
    }

    private static String readString(ByteBuffer payload) {
        if (payload.remaining() < Short.BYTES) {
            throw new IllegalArgumentException("payload too short for string length");
        }
        int length = Short.toUnsignedInt(payload.getShort());
        if (payload.remaining() < length) {
            throw new IllegalArgumentException("payload too short for string value");
        }
        byte[] bytes = new byte[length];
        payload.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long count() {
            return count;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count++;
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int read = super.read(b, off, len);
            if (read > 0) {
                count += read;
            }
            return read;
        }
    }
}
