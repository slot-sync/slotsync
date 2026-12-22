package top.bcw2.slotsync.cp.passkey;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import top.bcw2.slotsync.cp.ApiException;

/// WebAuthn 的验签部分：只支持 ES256 与 attestation `none`。
///
/// 注册与断言都要核三件事：`clientDataJSON` 的 type/challenge/origin、
/// `authData` 里的 rpIdHash 与 UP 标志、以及签名本身。写在这里而不是塞进
/// controller，是因为这些检查属于协议而不是 HTTP。
public final class WebAuthn {

    /// ES256（ECDSA P-256 + SHA-256）。
    public static final int ALG_ES256 = -7;

    private static final int FLAG_UP = 0x01;

    private static final int FLAG_AT = 0x40;

    private static final int SHA256_LENGTH = 32;

    private static final int AAGUID_LENGTH = 16;

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private WebAuthn() {
    }

    /// 注册结果：COSE 公钥按原字节保存，验签时再解析。
    public record Registration(String credentialId, String publicKey, int algorithm, long signCount,
            String transports) {
    }

    public static Registration verifyRegistration(String clientDataJson, String attestationObject,
            String expectedChallenge, String rpId, List<String> origins) {
        byte[] clientData = Base64Url.decode(clientDataJson);
        JsonNode data = clientData(clientData, "webauthn.create", expectedChallenge, origins);
        Map<Object, Object> attestation = asMap(Cbor.decode(Base64Url.decode(attestationObject)));
        String format = Cbor.asText(attestation.get("fmt"));
        if (!"none".equals(format)) {
            throw ApiException.invalid("unsupported attestation format");
        }
        byte[] authData = Cbor.asBytes(attestation.get("authData"));
        AuthenticatorData parsed = parse(authData, rpId, true);
        Map<Object, Object> coseKey = asMap(Cbor.decode(parsed.coseKey()));
        int algorithm = (int) Cbor.asLong(Cbor.get(coseKey, 3));
        if (algorithm != ALG_ES256) {
            throw ApiException.invalid("unsupported credential algorithm");
        }
        return new Registration(Base64Url.encode(parsed.credentialId()), Base64Url.encode(parsed.coseKey()),
                algorithm, parsed.signCount(), null);
    }

    /// 断言（登录）验签；返回新的签名计数器。
    public static long verifyAssertion(String clientDataJson, String authenticatorData, String signature,
            String expectedChallenge, String rpId, List<String> origins, PasskeyCredential credential) {
        byte[] clientData = Base64Url.decode(clientDataJson);
        clientData(clientData, "webauthn.get", expectedChallenge, origins);
        byte[] authData = Base64Url.decode(authenticatorData);
        AuthenticatorData parsed = parse(authData, rpId, false);
        byte[] signed = concat(authData, sha256(clientData));
        try {
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey(credential.publicKey()));
            verifier.update(signed);
            if (!verifier.verify(Base64Url.decode(signature))) {
                throw ApiException.invalid("passkey signature is invalid");
            }
        } catch (java.security.GeneralSecurityException ex) {
            throw ApiException.invalid("passkey signature could not be verified");
        }
        if (credential.signCount() > 0 && parsed.signCount() <= credential.signCount()) {
            throw ApiException.invalid("authenticator signature counter did not increase");
        }
        return parsed.signCount();
    }

    /// 把 COSE_Key（EC2 / P-256）转成 JDK 公钥。
    public static PublicKey publicKey(String coseKeyBase64Url) {
        Map<Object, Object> cose = asMap(Cbor.decode(Base64Url.decode(coseKeyBase64Url)));
        if (Cbor.asLong(Cbor.get(cose, 1)) != 2) {
            throw ApiException.invalid("COSE key is not an EC2 key");
        }
        if (Cbor.asLong(Cbor.get(cose, 3)) != ALG_ES256) {
            throw ApiException.invalid("COSE key is not ES256");
        }
        if (Cbor.asLong(Cbor.get(cose, -1)) != 1) {
            throw ApiException.invalid("COSE key is not on P-256");
        }
        ECPoint point = new ECPoint(coordinate(Cbor.asBytes(Cbor.get(cose, -2))),
                coordinate(Cbor.asBytes(Cbor.get(cose, -3))));
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
        } catch (java.security.GeneralSecurityException ex) {
            throw ApiException.invalid("COSE key could not be parsed");
        }
    }

    private static JsonNode clientData(byte[] clientData, String expectedType, String expectedChallenge,
            List<String> origins) {
        JsonNode node;
        try {
            node = JSON.readTree(clientData);
        } catch (JacksonException ex) {
            throw ApiException.invalid("clientDataJSON is not valid JSON");
        }
        if (!expectedType.equals(node.path("type").asString())) {
            throw ApiException.invalid("unexpected ceremony type");
        }
        if (!expectedChallenge.equals(node.path("challenge").asString())) {
            throw ApiException.invalid("passkey challenge mismatch");
        }
        String origin = node.path("origin").asString();
        if (origins.isEmpty() || origins.stream().noneMatch(origin::equalsIgnoreCase)) {
            throw ApiException.invalid("passkey origin is not allowed");
        }
        return node;
    }

    private static AuthenticatorData parse(byte[] authData, String rpId, boolean registration) {
        if (authData.length < SHA256_LENGTH + 5) {
            throw ApiException.invalid("authenticator data is too short");
        }
        byte[] rpIdHash = new byte[SHA256_LENGTH];
        System.arraycopy(authData, 0, rpIdHash, 0, SHA256_LENGTH);
        if (!MessageDigest.isEqual(rpIdHash, sha256(rpId.getBytes(StandardCharsets.UTF_8)))) {
            throw ApiException.invalid("authenticator is bound to a different relying party");
        }
        int flags = authData[SHA256_LENGTH] & 0xFF;
        if ((flags & FLAG_UP) == 0) {
            throw ApiException.invalid("user presence flag is not set");
        }
        long signCount = ((long) (authData[33] & 0xFF) << 24) | ((authData[34] & 0xFF) << 16)
                | ((authData[35] & 0xFF) << 8) | (authData[36] & 0xFF);
        if (registration) {
            if ((flags & FLAG_AT) == 0) {
                throw ApiException.invalid("attested credential data is missing");
            }
            int offset = 37 + AAGUID_LENGTH;
            if (authData.length < offset + 2) {
                throw ApiException.invalid("attested credential data is truncated");
            }
            int credentialLength = ((authData[offset] & 0xFF) << 8) | (authData[offset + 1] & 0xFF);
            offset += 2;
            if (credentialLength <= 0 || authData.length < offset + credentialLength) {
                throw ApiException.invalid("attested credential id is malformed");
            }
            byte[] credentialId = new byte[credentialLength];
            System.arraycopy(authData, offset, credentialId, 0, credentialLength);
            offset += credentialLength;
            byte[] cose = new byte[authData.length - offset];
            System.arraycopy(authData, offset, cose, 0, cose.length);
            return new AuthenticatorData(credentialId, signCount, cose);
        }
        // 断言响应不带 credential id：它来自请求体，由调用方比对。
        return new AuthenticatorData(new byte[0], signCount, new byte[0]);
    }

    /// COSE 的 x/y 是无符号大端字节串，转成 {@link BigInteger}（正数，前导零不影响取值）。
    private static BigInteger coordinate(byte[] bytes) {
        return new BigInteger(1, bytes);
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    private static byte[] concat(byte[] first, byte[] second) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(first.length + second.length);
        out.writeBytes(first);
        out.writeBytes(second);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> entries) {
            return (Map<Object, Object>) entries;
        }
        throw ApiException.invalid("expected a CBOR map");
    }

    private record AuthenticatorData(byte[] credentialId, long signCount, byte[] coseKey) {
    }
}
