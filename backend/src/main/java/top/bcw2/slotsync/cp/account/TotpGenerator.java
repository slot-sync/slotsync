package top.bcw2.slotsync.cp.account;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/// TOTP（RFC 6238，SHA-1 / 6 位 / 30 秒）的最小实现。
///
/// 不引第三方库：算法只有几十行，而且「自己实现」让窗口、位数、时间步长
/// 三个决定都摆在明面上——它们也是与主流认证器兼容的全部要求。
public final class TotpGenerator {

    private static final char[] BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

    private static final int SECRET_BYTES = 20;

    private static final int STEP_SECONDS = 30;

    private static final int DIGITS = 6;

    private static final SecureRandom RANDOM = new SecureRandom();

    private TotpGenerator() {
    }

    /// 新密钥：160 位随机，Base32 展示给认证器。
    public static String newSecret() {
        byte[] bytes = new byte[SECRET_BYTES];
        RANDOM.nextBytes(bytes);
        return base32(bytes);
    }

    /// 当前时间窗的动态码。
    public static String code(String secret, Instant at) {
        return code(secret, at.getEpochSecond() / STEP_SECONDS);
    }

    /// 校验动态码：允许前后各一个时间窗（时钟偏差与用户手速，共 ±30 秒）。
    public static boolean verify(String secret, String submitted, Instant at) {
        if (secret == null || submitted == null) {
            return false;
        }
        String trimmed = submitted.trim().replace(" ", "");
        if (trimmed.length() != DIGITS || !trimmed.chars().allMatch(Character::isDigit)) {
            return false;
        }
        long step = at.getEpochSecond() / STEP_SECONDS;
        for (long candidate = step - 1; candidate <= step + 1; candidate++) {
            if (trimmed.equals(code(secret, candidate))) {
                return true;
            }
        }
        return false;
    }

    static String code(String secret, long step) {
        byte[] key = base32Decode(secret);
        byte[] message = new byte[8];
        long value = step;
        for (int i = 7; i >= 0; i--) {
            message[i] = (byte) (value & 0xFF);
            value >>>= 8;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            byte[] digest = mac.doFinal(message);
            int offset = digest[digest.length - 1] & 0x0F;
            int binary = ((digest[offset] & 0x7F) << 24)
                    | ((digest[offset + 1] & 0xFF) << 16)
                    | ((digest[offset + 2] & 0xFF) << 8)
                    | (digest[offset + 3] & 0xFF);
            int otp = binary % 1_000_000;
            return String.format(Locale.ROOT, "%06d", otp);
        } catch (Exception ex) {
            throw new IllegalStateException("HmacSHA1 is not available", ex);
        }
    }

    static String base32(byte[] bytes) {
        StringBuilder out = new StringBuilder((bytes.length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xFF);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32[(buffer >> (bits - 5)) & 0x1F]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            out.append(BASE32[(buffer << (5 - bits)) & 0x1F]);
        }
        return out.toString();
    }

    static byte[] base32Decode(String text) {
        String normalized = text.trim().toUpperCase(Locale.ROOT).replace("=", "").replace(" ", "");
        byte[] out = new byte[normalized.length() * 5 / 8];
        int buffer = 0;
        int bits = 0;
        int index = 0;
        for (int i = 0; i < normalized.length(); i++) {
            int value = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(normalized.charAt(i));
            if (value < 0) {
                throw new IllegalArgumentException("invalid base32 character: " + normalized.charAt(i));
            }
            buffer = (buffer << 5) | value;
            bits += 5;
            if (bits >= 8) {
                out[index++] = (byte) ((buffer >> (bits - 8)) & 0xFF);
                bits -= 8;
            }
        }
        return out;
    }
}