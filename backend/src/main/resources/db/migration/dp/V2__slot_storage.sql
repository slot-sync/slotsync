-- W1-A 数据面存储：slot 当前态 + 版本历史 + 写活动聚合。
-- 版本号 = slot_version.id（数据库自增 id，全局单调递增，同时作为 ETag）；
-- slot.version 存该 slot 最新版本行的 id。
-- 内容为 opaque bytes；存续 slot 的版本元数据不裁剪，内容列可置空（GC 属 W1-B）。

CREATE TABLE slot (
    user_id    VARCHAR(64)  NOT NULL,
    cid        VARCHAR(128) NOT NULL,
    sid        VARCHAR(128) NOT NULL,
    version    BIGINT       NOT NULL, -- 当前版本 id（= 最新 slot_version.id）
    size       BIGINT       NOT NULL,
    created_at DATETIME(3)  NOT NULL,
    updated_at DATETIME(3)  NOT NULL,
    PRIMARY KEY (user_id, cid, sid)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE slot_version (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    user_id           VARCHAR(64)  NOT NULL,
    cid               VARCHAR(128) NOT NULL,
    sid               VARCHAR(128) NOT NULL,
    content           LONGBLOB     NULL,
    size              BIGINT       NOT NULL,
    created_at        DATETIME(3)  NOT NULL,
    is_checkpoint     TINYINT(1)   NOT NULL DEFAULT 0,
    content_reclaimed TINYINT(1)   NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    KEY idx_slot_version (user_id, cid, sid, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE slot_heat (
    user_id VARCHAR(64)  NOT NULL,
    cid     VARCHAR(128) NOT NULL,
    sid     VARCHAR(128) NOT NULL,
    day     DATE         NOT NULL,
    hits    BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, cid, sid, day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
