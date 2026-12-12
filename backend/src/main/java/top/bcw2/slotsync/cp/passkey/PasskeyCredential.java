package top.bcw2.slotsync.cp.passkey;

import java.time.Instant;

/// 一条已登记的 passkey。
///
/// `credentialId` 与 `publicKey` 都是 base64url 字符串：前者是浏览器 rawId，
/// 后者是 COSE_Key 的原字节（验签时再解析成 `ECPublicKey`）。
public record PasskeyCredential(String credentialId, String userId, String label, String publicKey,
        int algorithm, long signCount, String transports, Instant createdAt, Instant lastUsedAt) {
}