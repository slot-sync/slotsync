-- p2 安全套件（控制面库）：邮箱验证状态、一次性令牌、登录失败计数与锁定、
-- passkey 凭证、refresh token 轮换历史。
--
-- 全部为增量迁移：既有数据不需要回填，也不需要停机。账号日期字段沿用 V3 的
-- timestamp(6) 口径；user_id 仍是逻辑外键（不建跨 schema 外键，理由同 V3）。

-- 账号的验证状态。
--
-- 默认 true 是这条迁移的关键：已有账号一律视为已验证，切换配置不会追溯标记任何人
-- （issue 明确「enabling it locks nobody out」）。只有开关打开之后注册的账号才写入
-- false，并在激活成功后改成 true。
ALTER TABLE app_user
    ADD COLUMN email_verified boolean NOT NULL DEFAULT true,
    ADD COLUMN email_verified_at timestamp(6) NULL,
    -- 第二因素（TOTP，RFC 6238）：secret 为 Base32，激活前为空。
    -- 失去 passkey 的人用「密码 + TOTP」恢复访问，所以这一列是恢复路径的一部分。
    ADD COLUMN totp_secret varchar(64) NULL,
    ADD COLUMN totp_activated_at timestamp(6) NULL;

-- 一次性令牌：邮箱验证 / 自助重置 / 邮箱变更共用一张表，靠 purpose 区分。
--
-- 只存 SHA-256(token) 的十六进制：库被读走也拿不到可用的链接（与 access token 同口径）。
-- consumed_at 非空即已用，令牌一次性；expires_at 由各 purpose 的 TTL 写入，重置/验证
-- 的期限是需求项，不是实现细节。
CREATE TABLE account_token (
    id varchar(64) NOT NULL,
    user_id varchar(64) NOT NULL,
    purpose varchar(32) NOT NULL,
    token_hash varchar(64) NOT NULL,
    -- 邮箱变更时是新地址；其余 purpose 为 NULL。
    new_email varchar(320) NULL,
    expires_at timestamp(6) NOT NULL,
    consumed_at timestamp(6) NULL,
    created_at timestamp(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_account_token_hash (token_hash),
    KEY idx_account_token_user (user_id, purpose, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 认证尝试的 IP 维度计数：subject 形如 `ip:<addr>`。
--
-- 这张表只保留滑动窗口内的行（每次记录时顺手删窗口外的旧行），是「按 IP 最大重试」
-- 的唯一落点；user 维度的失败计数在 account_lockout 里，两者互不替代。
CREATE TABLE auth_attempt (
    id bigint NOT NULL AUTO_INCREMENT,
    subject varchar(320) NOT NULL,
    occurred_at timestamp(6) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_auth_attempt_subject (subject, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 账号级锁定状态：连续失败达到阈值后写 locked_until。
--
-- 自动释放与手工解锁共存：locked_until 过期即视为解锁（可配置关闭自动释放，改为
-- 永久锁定直到运维解锁），released_at/released_by 记录手工解锁的痕迹。
CREATE TABLE account_lockout (
    user_id varchar(64) NOT NULL,
    failures int NOT NULL DEFAULT 0,
    locked_until timestamp(6) NULL,
    last_failure_at timestamp(6) NULL,
    released_at timestamp(6) NULL,
    released_by varchar(64) NULL,
    PRIMARY KEY (user_id),
    KEY idx_account_lockout_locked (locked_until)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- passkey 凭证（WebAuthn）。
--
-- credential_id 是浏览器侧 rawId 的 base64url（无填充，最长 255 字节 → 340 字符）。
-- public_key 存 COSE_Key 的 base64url 原字节，验签时按 ES256 解析；
-- 只支持 attestation fmt = none（注册时客户端就要求 none，不做证书链校验）。
CREATE TABLE passkey_credential (
    credential_id varchar(512) NOT NULL,
    user_id varchar(64) NOT NULL,
    label varchar(64) NOT NULL,
    public_key text NOT NULL,
    algorithm int NOT NULL,
    sign_count bigint NOT NULL DEFAULT 0,
    transports varchar(128) NULL,
    created_at timestamp(6) NOT NULL,
    last_used_at timestamp(6) NULL,
    PRIMARY KEY (credential_id),
    KEY idx_passkey_credential_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- refresh token 轮换历史：每个被换掉的旧 token 的哈希。
--
-- 用途只有一个——重放检测。刷新时旧值被新值替换（reuseRefreshTokens=false），
-- 攻击者拿旧值来换，`oauth2_authorization.refresh_token_value` 已经查不到它；
-- 但这里能查到，于是整条 grant（authorization 行，连同它的 access token）被吊销。
-- oauth2_authorization.id 是 SAS 的 varchar(100)。
CREATE TABLE oauth2_refresh_rotation (
    token_hash char(64) NOT NULL,
    authorization_id varchar(100) NOT NULL,
    rotated_at timestamp(6) NOT NULL,
    PRIMARY KEY (token_hash),
    KEY idx_oauth2_refresh_rotation_auth (authorization_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
