-- 热力图按「名字」聚合，不按 incarnation 区分（issue #12 评论，2026-12-12）。
--
-- 同一个 sid 删掉再重建仍然是「同一个 slot」；同一个 cid 也一样。热力图是活动密度
-- 聚合，不是 slot 数据，所以重建/回收不应该把历史活动拆到不同 incarnation 或跟着删掉。
-- 只有整个 cid 身份被回收时，才随身份一起清掉。
--
-- V9 曾把 slot_heat 改成 (incarnation_id, day) 键控；这里重建回 (user, cid, sid, day)，
-- 并把同一名字/同一天的多行按 hits 求和合并。单向迁移。
CREATE TABLE slot_heat_new (
    user_id VARCHAR(64)  NOT NULL,
    cid     VARCHAR(128) NOT NULL,
    sid     VARCHAR(128) NOT NULL,
    day     DATE         NOT NULL,
    hits    BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, cid, sid, day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

INSERT INTO slot_heat_new (user_id, cid, sid, day, hits)
SELECT user_id, cid, sid, day, SUM(hits)
FROM slot_heat
GROUP BY user_id, cid, sid, day;

DROP TABLE slot_heat;
RENAME TABLE slot_heat_new TO slot_heat;
