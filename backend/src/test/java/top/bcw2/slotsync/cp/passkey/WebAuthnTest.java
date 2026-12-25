package top.bcw2.slotsync.cp.passkey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import org.springframework.http.HttpStatus;

import top.bcw2.slotsync.cp.ApiException;

class WebAuthnTest {

    private static final String RP_ID = "127.0.0.1";

    private static final String ORIGIN = "http://127.0.0.1:5173";

    private static final String CHALLENGE = "registration-challenge";

    private static final byte[] CREDENTIAL_ID = { 1, 2, 3, 4 };

    @Test
    void registrationReadsTheAlgorithmFromTheCoseKey() throws Exception {
        KeyPair keys = ecKeyPair();
        byte[] coseKey = coseKey(keys);
        byte[] authData = authenticatorData(coseKey, 0, 0x41);

        Map<Object, Object> attestation = new LinkedHashMap<>();
        attestation.put("fmt", "none");
        attestation.put("authData", authData);
        attestation.put("attStmt", Map.of());

        WebAuthn.Registration registration = WebAuthn.verifyRegistration(
                encodedClientData("webauthn.create", CHALLENGE, ORIGIN),
                Base64Url.encode(cbor(attestation)),
                CHALLENGE, RP_ID, List.of(ORIGIN));

        assertThat(registration.algorithm()).isEqualTo(WebAuthn.ALG_ES256);
        assertThat(registration.credentialId()).isEqualTo(Base64Url.encode(CREDENTIAL_ID));
        assertThat(registration.publicKey()).isEqualTo(Base64Url.encode(coseKey));
        assertThat(registration.signCount()).isZero();
        assertThat(registration.transports()).isNull();
    }

    @Test
    void assertionVerifiesWithTheRegisteredCoseKey() throws Exception {
        KeyPair keys = ecKeyPair();
        byte[] coseKey = coseKey(keys);
        String loginChallenge = "login-challenge";
        byte[] authData = authenticatorData(new byte[0], 1, 0x01);
        byte[] clientData = clientData("webauthn.get", loginChallenge, ORIGIN)
                .getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(concat(authData, sha256(clientData)));
        PasskeyCredential credential = new PasskeyCredential(Base64Url.encode(CREDENTIAL_ID), "u1",
                "passkey", Base64Url.encode(coseKey), WebAuthn.ALG_ES256, 0, null, Instant.now(), null);

        long signCount = WebAuthn.verifyAssertion(Base64Url.encode(clientData),
                Base64Url.encode(authData), Base64Url.encode(signer.sign()), loginChallenge,
                RP_ID, List.of(ORIGIN), credential);

        assertThat(signCount).isEqualTo(1);
    }

    @Test
    void malformedCborIsAnInvalidRequestInsteadOfA500() {
        assertThatThrownBy(() -> WebAuthn.verifyRegistration(
                encodedClientData("webauthn.create", CHALLENGE, ORIGIN),
                Base64Url.encode(new byte[] { (byte) 0xFF }),
                CHALLENGE, RP_ID, List.of(ORIGIN)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.code()).isEqualTo("invalid_request");
                });
    }

    @Test
    void missingDiscoveryFieldsAreAnInvalidRequestInsteadOfA500() {
        assertThatThrownBy(() -> WebAuthn.verifyRegistration(null,
                Base64Url.encode(new byte[] { 0x01 }), CHALLENGE, RP_ID, List.of(ORIGIN)))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(ex.code()).isEqualTo("invalid_request");
                });
    }

    private static KeyPair ecKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static byte[] coseKey(KeyPair keys) {
        ECPublicKey publicKey = (ECPublicKey) keys.getPublic();
        Map<Object, Object> cose = new LinkedHashMap<>();
        cose.put(1, 2);
        cose.put(3, WebAuthn.ALG_ES256);
        cose.put(-1, 1);
        cose.put(-2, fixedWidth(publicKey.getW().getAffineX()));
        cose.put(-3, fixedWidth(publicKey.getW().getAffineY()));
        return cbor(cose);
    }

    private static byte[] fixedWidth(BigInteger coordinate) {
        byte[] bytes = coordinate.toByteArray();
        if (bytes.length == 32) {
            return bytes;
        }
        byte[] result = new byte[32];
        int copyLength = Math.min(bytes.length, result.length);
        System.arraycopy(bytes, bytes.length - copyLength, result, result.length - copyLength, copyLength);
        return result;
    }

    private static byte[] authenticatorData(byte[] coseKey, long signCount, int flags) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(sha256(RP_ID.getBytes(StandardCharsets.UTF_8)));
        out.write(flags);
        out.write((int) (signCount >>> 24) & 0xFF);
        out.write((int) (signCount >>> 16) & 0xFF);
        out.write((int) (signCount >>> 8) & 0xFF);
        out.write((int) signCount & 0xFF);
        if ((flags & 0x40) != 0) {
            out.writeBytes(new byte[16]);
            out.write((CREDENTIAL_ID.length >> 8) & 0xFF);
            out.write(CREDENTIAL_ID.length & 0xFF);
            out.writeBytes(CREDENTIAL_ID);
            out.writeBytes(coseKey);
        }
        return out.toByteArray();
    }

    private static String clientData(String type, String challenge, String origin) {
        return "{\"type\":\"" + type + "\",\"challenge\":\"" + challenge
                + "\",\"origin\":\"" + origin + "\"}";
    }

    private static String encodedClientData(String type, String challenge, String origin) {
        return Base64Url.encode(clientData(type, challenge, origin).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = new byte[first.length + second.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    /// 测试用的最小 CBOR 编码器，仅覆盖 WebAuthn 的 map/整数/字节串/文本串。
    private static byte[] cbor(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeCbor(out, value);
        return out.toByteArray();
    }

    private static void writeCbor(ByteArrayOutputStream out, Object value) {
        if (value instanceof Integer number) {
            if (number >= 0) {
                writeHead(out, 0, number);
            } else {
                writeHead(out, 1, -1L - number);
            }
        } else if (value instanceof byte[] bytes) {
            writeHead(out, 2, bytes.length);
            out.writeBytes(bytes);
        } else if (value instanceof String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            writeHead(out, 3, bytes.length);
            out.writeBytes(bytes);
        } else if (value instanceof Map<?, ?> entries) {
            writeHead(out, 5, entries.size());
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                writeCbor(out, entry.getKey());
                writeCbor(out, entry.getValue());
            }
        } else {
            throw new IllegalArgumentException("unsupported test CBOR value: " + value);
        }
    }

    private static void writeHead(ByteArrayOutputStream out, int major, long value) {
        if (value < 24) {
            out.write((major << 5) | (int) value);
        } else if (value <= 0xFF) {
            out.write((major << 5) | 24);
            out.write((int) value);
        } else {
            throw new IllegalArgumentException("test CBOR length is too large: " + value);
        }
    }
}
