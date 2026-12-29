package top.bcw2.slotsync.common;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/// Version-bound accidental-corruption detection. This is deliberately a plain
/// SHA-256 digest, not a server signature or a defense against a malicious server.
public final class ContentIntegrity {
    private ContentIntegrity() {
    }

    public static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content == null ? new byte[0] : content));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /// RFC 9530 structured Digest field value.
    public static String digestHeader(byte[] content) {
        try {
            return "sha-256=:" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(content == null ? new byte[0] : content)) + ":";
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
