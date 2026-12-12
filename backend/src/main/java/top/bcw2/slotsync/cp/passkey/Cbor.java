package top.bcw2.slotsync.cp.passkey;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// 最小 CBOR 解码器：只覆盖 WebAuthn 用到的子集。
///
/// 需要它是因为 `attestationObject` 与 COSE 公钥都是 CBOR。支持无符号/负整数、
/// 字节串（含不定长分片）、文本串、数组、映射、标签（忽略标签语义）、
/// true/false/null。其它 major type 一律报错——WebAuthn 不会送浮点数。
public final class Cbor {

    private static final int BREAK = 0xFF;

    private final byte[] data;

    private int offset;

    private Cbor(byte[] data) {
        this.data = data;
    }

    public static Object decode(byte[] data) {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("empty CBOR payload");
        }
        Cbor parser = new Cbor(data);
        Object value = parser.parse();
        if (parser.offset != data.length) {
            throw new IllegalArgumentException("trailing bytes after CBOR value");
        }
        return value;
    }

    private Object parse() {
        if (this.offset >= this.data.length) {
            throw new IllegalArgumentException("truncated CBOR payload");
        }
        int initial = this.data[this.offset++] & 0xFF;
        int major = initial >>> 5;
        int info = initial & 0x1F;
        if (major == 7) {
            return simple(info);
        }
        long argument = argument(info);
        return switch (major) {
            case 0 -> argument;
            case 1 -> -1L - argument;
            case 2 -> bytes(argument);
            case 3 -> new String(bytes(argument), StandardCharsets.UTF_8);
            case 4 -> array(argument);
            case 5 -> map(argument);
            case 6 -> parse();
            default -> throw new IllegalArgumentException("unsupported CBOR major type " + major);
        };
    }

    private Object simple(int info) {
        return switch (info) {
            case 20 -> Boolean.FALSE;
            case 21 -> Boolean.TRUE;
            case 22 -> null;
            default -> throw new IllegalArgumentException("unsupported CBOR simple value " + info);
        };
    }

    private long argument(int info) {
        if (info < 24) {
            return info;
        }
        return switch (info) {
            case 24 -> read(1);
            case 25 -> read(2);
            case 26 -> read(4);
            case 27 -> read(8);
            case 31 -> -1L;
            default -> throw new IllegalArgumentException("unsupported CBOR length " + info);
        };
    }

    private long read(int count) {
        long value = 0;
        for (int i = 0; i < count; i++) {
            if (this.offset >= this.data.length) {
                throw new IllegalArgumentException("truncated CBOR length");
            }
            value = (value << 8) | (this.data[this.offset++] & 0xFF);
        }
        return value;
    }

    private byte[] bytes(long length) {
        if (length < 0) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (true) {
                if (this.offset >= this.data.length) {
                    throw new IllegalArgumentException("truncated indefinite byte string");
                }
                if ((this.data[this.offset] & 0xFF) == BREAK) {
                    this.offset++;
                    return out.toByteArray();
                }
                int chunkInitial = this.data[this.offset++] & 0xFF;
                if ((chunkInitial >>> 5) != 2) {
                    throw new IllegalArgumentException("expected byte string chunk inside indefinite string");
                }
                out.writeBytes(bytes(argument(chunkInitial & 0x1F)));
            }
        }
        if (length > this.data.length - this.offset) {
            throw new IllegalArgumentException("truncated CBOR byte string");
        }
        byte[] slice = new byte[(int) length];
        System.arraycopy(this.data, this.offset, slice, 0, (int) length);
        this.offset += (int) length;
        return slice;
    }

    private List<Object> array(long length) {
        List<Object> out = new ArrayList<>();
        if (length < 0) {
            while (true) {
                if (this.offset < this.data.length && (this.data[this.offset] & 0xFF) == BREAK) {
                    this.offset++;
                    return out;
                }
                out.add(parse());
            }
        }
        for (long i = 0; i < length; i++) {
            out.add(parse());
        }
        return out;
    }

    private Map<Object, Object> map(long length) {
        Map<Object, Object> out = new LinkedHashMap<>();
        if (length < 0) {
            while (true) {
                if (this.offset < this.data.length && (this.data[this.offset] & 0xFF) == BREAK) {
                    this.offset++;
                    return out;
                }
                Object key = parse();
                out.put(key, parse());
            }
        }
        for (long i = 0; i < length; i++) {
            Object key = parse();
            out.put(key, parse());
        }
        return out;
    }

    /// 读取映射里某个数字键对应的值（COSE 键是整数）。
    public static Object get(Object map, long key) {
        if (!(map instanceof Map<?, ?> entries)) {
            throw new IllegalArgumentException("expected CBOR map");
        }
        return entries.get(key);
    }

    public static long asLong(Object value) {
        if (value instanceof Long number) {
            return number;
        }
        throw new IllegalArgumentException("expected CBOR integer");
    }

    public static byte[] asBytes(Object value) {
        if (value instanceof byte[] bytes) {
            return bytes;
        }
        throw new IllegalArgumentException("expected CBOR byte string");
    }

    public static String asText(Object value) {
        if (value instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException("expected CBOR text string");
    }
}