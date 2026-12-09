package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.junit.jupiter.api.Test;

class HashedJdbcOAuth2AuthorizationServiceTest {

    /// 反查 SQL 必须是可走索引的等值比较。
    ///
    /// 列在 V5 迁移里从 blob 改成了 varchar(64) 并建了索引；写成
    /// `CAST(access_token_value AS CHAR) = ?` 会让索引失效、退回全表扫描，
    /// 而数据面每个请求都要 introspect 一次 access token。
    @Test
    void theAccessTokenLookupIsAnIndexedEquality() {
        String sql = HashedJdbcOAuth2AuthorizationService.SELECT_ID_BY_ACCESS_TOKEN_HASH;

        assertThat(sql).isEqualTo("SELECT id FROM oauth2_authorization WHERE access_token_value = ?");
        assertThat(sql).doesNotContain("CAST");
    }

    @Test
    void theHashIs64LowercaseHexCharacters() {
        String hash = HashedJdbcOAuth2AuthorizationService.hash("a-raw-access-token");

        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(HashedJdbcOAuth2AuthorizationService.isHashed(hash)).isTrue();
        assertThat(HashedJdbcOAuth2AuthorizationService.isHashed("a-raw-access-token")).isFalse();
    }

    /// 迁移里的列宽必须装得下代码写进去的值。
    ///
    /// 哈希 64 字符 → access_token_value 至少 varchar(64)；SAS 7.2 的授权码/refresh
    /// token 是 Base64StringKeyGenerator(96 bytes) → base64url 无填充 = 128 字符。
    /// 列宽不够时 MySQL 会直接报错（而不是截断凭据），所以这里把两边钉在一起。
    @Test
    void theMigrationKeepsTheColumnWidthsInSync() throws Exception {
        String migration = migration("V5__token_lookup_indexes.sql");

        assertThat(migration).contains("access_token_value varchar(64)");
        assertThat(migration).contains("refresh_token_value varchar(128)");
        assertThat(migration).contains("authorization_code_value varchar(128)");
        assertThat(HashedJdbcOAuth2AuthorizationService.hash("x")).hasSizeLessThanOrEqualTo(64);
    }

    private static String migration(String name) throws Exception {
        try (InputStream stream = Objects.requireNonNull(
                HashedJdbcOAuth2AuthorizationServiceTest.class.getResourceAsStream("/db/migration/cp/" + name),
                "migration not on the classpath: " + name)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
