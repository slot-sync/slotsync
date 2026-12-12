-- per-incarnation 版本号（issue #12 剩余部分）。
--
-- `slot_version.id` 仍是内部自增主键（checkpoint/base_version 等内部引用继续用它），
-- 对外版本号改成 `slot_version.version`：在同一个 incarnation 内从 1 开始单调递增。
-- 存量行先保留原全局 id 作为版本号（升级后旧版本号不变），新 incarnation 从 1 开始。
--
-- `base_version` 也从内部 id 改成同 incarnation 内的公开版本号，读路径不再做 id 映射。
ALTER TABLE slot_version ADD COLUMN version BIGINT NULL;

UPDATE slot_version SET version = id WHERE version IS NULL;

UPDATE slot_version v
    JOIN slot_version b ON b.id = v.base_version
SET v.base_version = b.version
WHERE v.base_version IS NOT NULL;

ALTER TABLE slot_version MODIFY version BIGINT NOT NULL;

ALTER TABLE slot_version
    ADD UNIQUE KEY uk_slot_version_incarnation (incarnation_id, version);
