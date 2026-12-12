package top.bcw2.slotsync.cp.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/// TOTP 生成与校验：RFC 6238 的 SHA-1 / 6 位向量，以及 ±1 步的时钟漂移容忍。
class TotpGeneratorTest {

    /// RFC 6238 附录 B 的种子（ASCII "12345678901234567890"）。
    private static final String RFC_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    @Test
    void generatesRfc6238Vectors() {
        // 哪来的奇妙数字……（？
        // T=59s → 计数器 1，SHA-1 截断成 6 位是 287082。
        assertThat(TotpGenerator.code(RFC_SECRET, Instant.ofEpochSecond(59))).isEqualTo("287082");
        // 同一个 30 秒窗口内不变（窗口是 [30s, 60s)）。
        assertThat(TotpGenerator.code(RFC_SECRET, Instant.ofEpochSecond(45))).isEqualTo("287082");
        // 跨到下个窗口就换码（T=60s → 计数器 2，RFC 8 位向量 35915263 的 6 位版）。
        assertThat(TotpGenerator.code(RFC_SECRET, Instant.ofEpochSecond(60))).isEqualTo("359152");
        // T=1111111109 → 计数器 37037036；RFC 的 8 位向量 07081804 截成 6 位是 081804。
        assertThat(TotpGenerator.code(RFC_SECRET, Instant.ofEpochSecond(1111111109))).isEqualTo("081804");
    }

    @Test
    void newSecretIsBase32AndRoundTrips() {
        String secret = TotpGenerator.newSecret();
        assertThat(secret).hasSize(32).matches("[A-Z2-7]+");
        assertThat(TotpGenerator.base32(TotpGenerator.base32Decode(secret))).isEqualTo(secret);
        assertThat(TotpGenerator.code(secret, Instant.ofEpochSecond(59))).matches("\\d{6}");
    }

    @Test
    void verifyAcceptsOneStepOfDriftAndRejectsFarSteps() {
        Instant at = Instant.ofEpochSecond(59);
        String code = TotpGenerator.code(RFC_SECRET, at);

        assertThat(TotpGenerator.verify(RFC_SECRET, code, at)).isTrue();
        assertThat(TotpGenerator.verify(RFC_SECRET, code, at.plusSeconds(30))).isTrue();
        assertThat(TotpGenerator.verify(RFC_SECRET, code, at.minusSeconds(30))).isTrue();

        assertThat(TotpGenerator.verify(RFC_SECRET, code, at.plusSeconds(90))).isFalse();
        assertThat(TotpGenerator.verify(RFC_SECRET, "000000", at)).isFalse();
        assertThat(TotpGenerator.verify(RFC_SECRET, "", at)).isFalse();
        assertThat(TotpGenerator.verify(RFC_SECRET, null, at)).isFalse();
    }
}
