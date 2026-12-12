package top.bcw2.slotsync.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/// 一次性令牌与挑战值的生成/编码工具（安全套件共用）。
///
/// 三条约定：
/// - 令牌是 32 字节 `SecureRandom`，base64url 无填充（43 字符），够长且对 URL 安全；
/// - 落库只存 `SHA-256(token)` 的 64 位小写十六进制，与 access token 哈希口径一致
///   （见 `oauth/HashedJdbcOAuth2AuthorizationService`）；
/// - WebAuthn 的 challenge / credential id / COSE 公钥同样用 base64url 无填充编码，
///   与浏览器 `PublicKeyCredential` 的 JSON 形态一致。
public final class SecureTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private static final Base64.Decoder B64URL_DECODER = Base64.getUrlDecoder();

    private SecureTokens() {
    }

    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return B64URL.encodeToString(bytes);
    }

    public static String newChallenge() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return B64URL.encodeToString(bytes);
    }

    public static String hash(String token) {
        return HexFormat.of().formatHex(sha256(token));
    }

    public static byte[] sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public static String base64Url(byte[] value) {
        return B64URL.encodeToString(value);
    }

    /// 解析 base64url；非法输入抛 {@link IllegalArgumentException}（调用方转成协议错误）。
    public static byte[] fromBase64Url(String value) {
        if (value == null) {
            throw new IllegalArgumentException("missing base64url value");
        }
        try {
            return B64URL_DECODER.decode(value);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("invalid base64url value", ex);
        }
    }

    /// 定长比较：避免按字节短路泄露令牌前缀。
    public static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }
}
