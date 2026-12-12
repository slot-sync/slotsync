-- 数据行按 incarnation 键控（issue #12 第二部分）。
--
-- 可空列 + 外键：存量行由启动时的回填 runner 建立 incarnation 并填值；
-- 外键 RESTRICT 保证「还有子行时父行删不掉」，回收事务靠它兜底。
ALTER TABLE slot ADD COLUMN incarnation_id BIGINT NULL;
ALTER TABLE slot_version ADD COLUMN incarnation_id BIGINT NULL;
ALTER TABLE slot_heat ADD COLUMN incarnation_id BIGINT NULL;

ALTER TABLE slot
    ADD CONSTRAINT fk_slot_incarnation
        FOREIGN KEY (incarnation_id) REFERENCES slot_incarnation (id) ON DELETE RESTRICT;

ALTER TABLE slot_version
    ADD CONSTRAINT fk_slot_version_incarnation
        FOREIGN KEY (incarnation_id) REFERENCES slot_incarnation (id) ON DELETE RESTRICT;

ALTER TABLE slot_heat
    ADD CONSTRAINT fk_slot_heat_incarnation
        FOREIGN KEY (incarnation_id) REFERENCES slot_incarnation (id) ON DELETE RESTRICT;
