package top.bcw2.slotsync.metadata;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/// 元数据日志文件的二进制格式与读取逻辑（无分隔符、无文字标记）。
///
/// 文件布局（所有整数都是大端序 big-endian）：
///
/// ```text
/// 文件头:
///   int64 baseEpochMillis            基准时间（UTC epoch 毫秒）。除时间外不写任何文字性内容。
///
/// 记录（首尾相接，无分隔符）:
///   uint8  flag                      0 = 新数据；1 = 与上一条记录的数据完全相同
///   uint32 sampleOffsetMillis        采样时间 - baseEpochMillis
///   flag == 0 时紧跟:
///     uint32 payloadLength
///     byte[payloadLength] payload     slot 列表（见下）
///
/// payload:
///   uint32 slotCount
///   重复 slotCount 次:
///     uint16 userIdLength   + UTF-8 userId
///     uint16 cidLength      + UTF-8 cid
///     uint16 sidLength      + UTF-8 sid
///     int64  version
///     int64  incarnation
///     int64  size
///     int64  updatedAtOffsetMillis       slot.updated_at - baseEpochMillis（有符号，可早于基准）
/// ```
///
/// 读取逻辑（[#read] 的实现）：
/// 1. 先读 8 字节得到 `baseEpochMillis`；后续所有时间都是相对它的 offset。
/// 2. 循环读记录，直到文件结束或遇到不完整/损坏的尾部（崩溃时可能只写了一半最后一条）。
/// 3. 每条记录先读 1 字节 flag 和 4 字节采样时间 offset。
///    - flag == 1：没有 payload，数据复用上一条记录的 slot 列表；如果前面没有任何记录，视为损坏并停止。
///    - flag == 0：读 payloadLength 与 payload，解码出 slot 列表。
/// 4. 记录时间是 `baseEpochMillis + sampleOffsetMillis`；slot.updated_at 是
///    `baseEpochMillis + updatedAtOffsetMillis`。
/// 5. 只保留完整解析到字节边界的记录数，`validBytes` 之前的内容才被信任；写入方追加时会截掉尾部残片。
///
/// 同一条记录的 flag 只由调用方（[MetadataJournalWriter]）根据「slot 列表是否与上一条相同」决定。
public final class MetadataJournalFormat {

    /// 文件头的固定长度：8 字节基准时间。
    public static final int HEADER_BYTES = Long.BYTES;

    /// 记录首字节：后面跟着完整 payload（新数据）。
    public static final int FLAG_FULL = 0;

    /// 记录首字节：与上一条记录相同，没有 payload。
    public static final int FLAG_UNCHANGED = 1;

    /// 单条 slot 在最小编码下至少占用的字节数（3 个 uint16 长度 + 4 个 int64）。
    private static final int MIN_SLOT_BYTES = 3 * Short.BYTES + 4 * Long.BYTES;

    private static final long MAX_UINT32 = 0xFFFF_FFFFL;

    private MetadataJournalFormat() {
    }

    /// 一条已解码记录：采样时间（绝对毫秒）与该时刻生效的 slot 列表（flag=1 时是继承来的列表）。
    public record Sample(long sampledAtMillis, List<ArchivedSlotMetadata> slots) {
    }

    /// 一个日志文件的解码结果。
    ///
    /// @param baseEpochMillis 文件头基准时间；文件不足 8 字节时为 0
    /// @param samples        所有完整记录（按文件顺序）
    /// @param validBytes     从文件开头起完整有效内容的字节数；小于文件长度说明尾部有残片
    public record Journal(long baseEpochMillis, List<Sample> samples, int validBytes) {
    }

    /// 编码文件头（基准时间）。
    public static byte[] encodeHeader(long baseEpochMillis) {
        return ByteBuffer.allocate(HEADER_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(baseEpochMillis)
                .array();
    }

    /// 编码一条记录。`unchanged == true` 时只写 flag=1 + 采样时间 offset，不写 payload。
    public static byte[] encodeSample(long baseEpochMillis, long sampledAtMillis,
            List<ArchivedSlotMetadata> slots, boolean unchanged) {
        long offset = sampledAtMillis - baseEpochMillis;
        if (offset < 0 || offset > MAX_UINT32) {
            throw new IllegalArgumentException(
                    "sample offset out of uint32 range: " + offset + " (base=" + baseEpochMillis
                            + ", sampledAt=" + sampledAtMillis + ")");
        }

        if (unchanged) {
            return ByteBuffer.allocate(1 + Integer.BYTES)
                    .order(ByteOrder.BIG_ENDIAN)
                    .put((byte) FLAG_UNCHANGED)
                    .putInt((int) offset)
                    .array();
        }

        byte[] payload = encodePayload(baseEpochMillis, slots);
        return ByteBuffer.allocate(1 + Integer.BYTES + Integer.BYTES + payload.length)
                .order(ByteOrder.BIG_ENDIAN)
                .put((byte) FLAG_FULL)
                .putInt((int) offset)
                .putInt(payload.length)
                .put(payload)
                .array();
    }

    /// 编码 slot 列表 payload；时间使用相对 `baseEpochMillis` 的 offset。
    public static byte[] encodePayload(long baseEpochMillis, List<ArchivedSlotMetadata> slots) {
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
            // ByteArrayOutputStream 不会抛 IOException；这里只是满足编译器的受检异常。
            throw new UncheckedIOException(ex);
        }
    }

    /// 读取并解码整个日志文件。尾部不完整或损坏时只保留之前的完整记录，不抛异常；
    /// 调用方可用 [Journal#validBytes] 截断尾部（追加写入时由 [MetadataJournalWriter] 负责）。
    public static Journal read(Path file) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException ex) {
            throw new UncheckedIOException("unable to read metadata journal " + file, ex);
        }
        if (bytes.length < HEADER_BYTES) {
            return new Journal(0L, List.of(), 0);
        }

        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        long baseEpochMillis = buffer.getLong();
        List<Sample> samples = new ArrayList<>();
        List<ArchivedSlotMetadata> previousSlots = null;
        int validBytes = HEADER_BYTES;

        while (buffer.remaining() > 0) {
            // 记录至少要有 1 字节 flag + 4 字节采样时间 offset。
            if (buffer.remaining() < 1 + Integer.BYTES) {
                break;
            }
            int flag = buffer.get() & 0xFF;
            if (flag != FLAG_FULL && flag != FLAG_UNCHANGED) {
                break;
            }
            long sampleOffset = Integer.toUnsignedLong(buffer.getInt());
            List<ArchivedSlotMetadata> slots;

            if (flag == FLAG_UNCHANGED) {
                if (previousSlots == null) {
                    // 没有上一条记录可以复用，是坏数据。
                    break;
                }
                slots = previousSlots;
            } else {
                if (buffer.remaining() < Integer.BYTES) {
                    break;
                }
                int payloadLength = buffer.getInt();
                if (payloadLength < 0 || payloadLength > buffer.remaining()) {
                    break;
                }
                ByteBuffer payload = buffer.slice().order(ByteOrder.BIG_ENDIAN);
                payload.limit(payloadLength);
                try {
                    slots = decodePayload(payload, baseEpochMillis);
                } catch (RuntimeException ex) {
                    // 损坏的 payload：本次读取到此为止，之前的完整记录仍有效。
                    break;
                }
                buffer.position(buffer.position() + payloadLength);
            }

            samples.add(new Sample(baseEpochMillis + sampleOffset, slots));
            previousSlots = slots;
            validBytes = buffer.position();
        }

        return new Journal(baseEpochMillis, List.copyOf(samples), validBytes);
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
            slots.add(new ArchivedSlotMetadata(
                    userId,
                    cid,
                    sid,
                    version,
                    incarnation,
                    size,
                    Instant.ofEpochMilli(baseEpochMillis + updatedAtOffset)));
        }
        if (payload.hasRemaining()) {
            throw new IllegalArgumentException("payload has " + payload.remaining() + " trailing bytes");
        }
        return List.copyOf(slots);
    }

    private static void writeString(DataOutputStream data, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > Short.MAX_VALUE * 2 + 1) {
            throw new IllegalArgumentException("string too long for uint16 length prefix: " + value.length());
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
}
