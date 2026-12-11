-- 账号、cid 策略与删除墓碑（控制面库）。
--
-- 控制面只承载账号/凭证/cid 生命周期，slot 内容仍在数据面（dp）库；
-- 因此这里的 user_id 只是逻辑外键，不建跨 schema 外键（跨库迁移与 GC 都要求松耦合）。
CREATE TABLE app_user (
    id varchar(64) NOT NULL,
    email varchar(320) NOT NULL,
    email_normalized varchar(320) NOT NULL,
    password_hash varchar(100) NOT NULL,
    created_at timestamp(6) NOT NULL,
    PRIMARY KEY (id),
    -- 邮箱大小写不敏感（应用层先 normalize 再落库；唯一索引兜住并发注册）
    UNIQUE KEY uk_app_user_email (email_normalized)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- cid 与策略同事务创建：一行即 cid 的生命周期记录，policy_json 为完整策略 spec（含 v）。
-- 策略修改只允许经 WebUI 的 PUT policy，客户端注册时是初始值的唯一窗口。
CREATE TABLE client_namespace (
    user_id varchar(64) NOT NULL,
    cid varchar(128) NOT NULL,
    policy_json json NOT NULL,
    created_at timestamp(6) NOT NULL,
    updated_at timestamp(6) NOT NULL,
    PRIMARY KEY (user_id, cid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 删除墓碑：粒度 (user_id, cid)，账号级用 cid = ''（MySQL 唯一索引对 NULL 不去重，
-- 故不用 NULL 表达账号级）。GC 净化确认后才删除墓碑。
CREATE TABLE deletion_tombstone (
    user_id varchar(64) NOT NULL,
    cid varchar(128) NOT NULL DEFAULT '',
    created_at timestamp(6) NOT NULL,
    PRIMARY KEY (user_id, cid),
    KEY idx_deletion_tombstone_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 吊销全部 token / 按设备列 token 都按 principal_name 过滤；V2 建表时未建此索引。
CREATE INDEX idx_oauth2_authorization_principal ON oauth2_authorization (principal_name);