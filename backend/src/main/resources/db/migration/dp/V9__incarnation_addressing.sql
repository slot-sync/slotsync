-- 数据行按 incarnation 真正键控（issue #12 第三部分）。
--
-- V8 只加了 incarnation_id 列与外键；slot/slot_heat 的旧主键仍按 (user, cid, sid)。
-- slot 删除改成 retire、数据保留到 GC 之后，同一 (user, cid, sid) 会同时存在
-- retired 与 live 两个 incarnation 的数据行，旧主键必须让位：
--   * slot：一个 incarnation 一行（唯一键 incarnation_id）；
--   * slot_heat：按 (incarnation_id, day) 聚合，删除后重建不会把热力记到旧 incarnation；
--   * slot_version：id 是全局自增主键，补 (incarnation_id, id) 索引供按 incarnation 读。
--
-- 这些列/键在回填完成前仍可空：旧库启动时 Flyway 先跑（V9），LivenessBackfill 再回填，
-- 因此这里不能加 NOT NULL，也不能假设 incarnation_id 已经有值。单向迁移：回滚只能靠备份。
ALTER TABLE slot DROP PRIMARY KEY;
ALTER TABLE slot ADD UNIQUE KEY uk_slot_incarnation (incarnation_id);
ALTER TABLE slot ADD KEY idx_slot_lookup (user_id, cid, sid);

ALTER TABLE slot_version ADD KEY idx_slot_version_incarnation (incarnation_id, id);

ALTER TABLE slot_heat DROP PRIMARY KEY;
ALTER TABLE slot_heat ADD UNIQUE KEY uk_slot_heat_incarnation (incarnation_id, day);
ALTER TABLE slot_heat ADD KEY idx_slot_heat_lookup (user_id, cid, sid);
