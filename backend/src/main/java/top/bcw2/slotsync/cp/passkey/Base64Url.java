package top.bcw2.slotsync.cp.passkey;

import java.util.Base64;

/// WebAuthn 协议层统一使用无填充的 base64url（浏览器 JSON 里就是这个形态）。
public final class Base64Url {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private Base64Url() {
    }

    public static String encode(byte[] bytes) {
        return ENCODER.encodeToString(bytes);
    }

    public static byte[] decode(String text) {
        if (text == null) {
            throw top.bcw2.slotsync.cp.ApiException.invalid("missing base64url value");
        }
        try {
            return DECODER.decode(text);
        } catch (IllegalArgumentException ex) {
            throw top.bcw2.slotsync.cp.ApiException.invalid("malformed base64url value");
        }
    }
}
