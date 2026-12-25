-- 管理员面板、运行时配额与手动校准（issue #36）。
--
-- 全部为增量迁移：p1/p2 已存在的实例在升级后必须有人能打开管理面板，
-- 所以把「已存在账号里最早注册的那一位」提升为首位管理员；
-- 全新实例还没有任何账号，由首次注册在同一事务里原子地认领首位管理员
-- （instance_state 的单例行充当认领标记，靠主键冲突串行化并发注册）。

ALTER TABLE app_user
    ADD COLUMN is_admin boolean NOT NULL DEFAULT false;

-- 实例级状态：id 恒为 1 的单例行；first_admin_user_id 记录首位管理员（审计用）。
-- 行不存在 = 全新实例，首位尚未被认领。
CREATE TABLE instance_state (
    id tinyint NOT NULL,
    first_admin_user_id varchar(64) NULL,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 升级既有实例：最早注册的账号成为管理员，并标记首位已认领。
INSERT INTO instance_state (id)
SELECT 1 WHERE EXISTS (SELECT 1 FROM app_user);

UPDATE app_user
SET is_admin = true
WHERE id IN (
    SELECT id FROM (
        SELECT id FROM app_user ORDER BY created_at ASC, id ASC LIMIT 1
    ) AS first_user
);

UPDATE instance_state
SET first_admin_user_id = (
    SELECT id FROM (
        SELECT id FROM app_user ORDER BY created_at ASC, id ASC LIMIT 1
    ) AS first_admin
)
WHERE id = 1;

-- 管理员为某个用户单独设定的总字节上限；没有行 = 使用实例默认（instance_setting 或 yaml）。
CREATE TABLE user_quota (
    user_id varchar(64) NOT NULL,
    max_user_bytes bigint NOT NULL,
    updated_at timestamp(6) NOT NULL,
    PRIMARY KEY (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- cid 级配额：和用户总上限同时生效（任一超限都拒绝写入）；没有行 = 跟随实例默认。
CREATE TABLE cid_quota (
    user_id varchar(64) NOT NULL,
    cid varchar(128) NOT NULL,
    max_cid_bytes bigint NOT NULL,
    updated_at timestamp(6) NOT NULL,
    PRIMARY KEY (user_id, cid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 管理面板可改的实例参数（yaml 只是默认值的来源，落库后以面板为准）。
CREATE TABLE instance_setting (
    setting_key varchar(64) NOT NULL,
    setting_value bigint NOT NULL,
    updated_at timestamp(6) NOT NULL,
    PRIMARY KEY (setting_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 手动校准的结果快照：report_json 保存当时按数据库字节重新汇总出来的用量。
CREATE TABLE calibration_run (
    id varchar(64) NOT NULL,
    created_at timestamp(6) NOT NULL,
    requested_by varchar(64) NOT NULL,
    report_json longtext NOT NULL,
    PRIMARY KEY (id),
    KEY idx_calibration_run_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
