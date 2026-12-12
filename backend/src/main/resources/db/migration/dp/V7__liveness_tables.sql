-- cid 身份与存活（issue #12）：控制面在 cid 创建时分配 cid_id；数据面记录一份派生副本，
-- GC 因此在数据面本地就能枚举身份，再逐个问控制面「还活着吗」。
CREATE TABLE cid_liveness (
    user_id    VARCHAR(64)  NOT NULL,
    cid        VARCHAR(128) NOT NULL,
    cid_id     CHAR(36)     NOT NULL,
    alive      TINYINT(1)   NOT NULL DEFAULT 1,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (user_id, cid),
    UNIQUE KEY uk_cid_liveness_id (cid_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

-- slot incarnation（issue #12）：sid 名字不是身份；每次 slot 删除后重建会开新 incarnation。
-- 外键 RESTRICT 保证「还有子行时父行删不掉」——回收事务靠它兜底。
CREATE TABLE slot_incarnation (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    cid_id      CHAR(36)     NOT NULL,
    sid         VARCHAR(128) NOT NULL,
    incarnation BIGINT       NOT NULL,
    retired     TINYINT(1)   NOT NULL DEFAULT 0,
    created_at  TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uk_slot_incarnation (cid_id, sid, incarnation),
    KEY idx_slot_incarnation_live (cid_id, sid, retired),
    CONSTRAINT fk_slot_incarnation_cid
        FOREIGN KEY (cid_id) REFERENCES cid_liveness (cid_id) ON DELETE RESTRICT
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
