-- token 反查走索引。
--
-- 背景：SAS 的 findByToken 直接 `WHERE access_token_value = ?` / `refresh_token_value = ?`
-- / `authorization_code_value = ?`，三个列都是 blob —— MySQL 只能全表扫描。数据面每个请求
-- 都要 introspect 一次 access token，控制面列/吊销 token 又按 principal_name 扫全表，
-- token 表一大这些都是慢查询。
--
-- 做法：三个 token 值列改成定长 varchar 并建索引。
-- - access_token_value 存 SHA-256 十六进制 = 64 字符
--   （见 oauth/HashedJdbcOAuth2AuthorizationService）
-- - refresh_token_value / authorization_code_value 存原值：SAS 7.2 的生成器与本项目的
--   PublicClientRefreshTokenGenerator 都是 Base64StringKeyGenerator(96 bytes)，
--   base64url 无填充 = 128 字符
--
-- principal_name（控制面按用户查/吊销授权的入口）已经有索引了：V3 建表时就补了
-- idx_oauth2_authorization_principal，这里不要再建一遍（同名索引会直接报
-- Duplicate key name，迁移直接失败）。
--
-- 改列类型不影响 SAS：它启动时读 DatabaseMetaData 判断列类型，列不是 BLOB 就按 String
-- 绑定与读取（JdbcOAuth2AuthorizationService#mapToSqlParameter /
-- AbstractOAuth2AuthorizationRowMapper#getLobValue）。
--
-- 列用 ascii_bin 而不是表默认的 utf8mb4_0900_ai_ci：token 是 ASCII 文本，bin 排序规则
-- 是逐字节比较（大小写敏感），避免「两个只差大小写的 token 判成同一个」；顺带索引更小。
--
-- 注意：blob → varchar 要求存量值不超过新列宽。本项目 access_token_value 一直存 64 字符
-- 哈希，另两列存 128 字符原值，都满足；若将来 SAS 换成更长的生成器，先加宽列再升级，
-- 否则这条迁移会直接失败（宁可启动失败，也不要截断凭据）。
--
-- V2 的注释写着「BLOB 类型保持不变，避免改列」——那是当时没有索引需求时的决定，
-- 这条迁移推翻了它：列类型必须与「这里存的是一段定长文本」的事实相符，索引才有意义。
-- V2 已上线不能再改（Flyway 校验 checksum），所以改列写在这里。
ALTER TABLE oauth2_authorization
    MODIFY access_token_value varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
ALTER TABLE oauth2_authorization
    MODIFY refresh_token_value varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
ALTER TABLE oauth2_authorization
    MODIFY authorization_code_value varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL;
CREATE INDEX idx_oauth2_authorization_access_token ON oauth2_authorization (access_token_value);
CREATE INDEX idx_oauth2_authorization_refresh_token ON oauth2_authorization (refresh_token_value);
CREATE INDEX idx_oauth2_authorization_code ON oauth2_authorization (authorization_code_value);
