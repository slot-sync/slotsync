-- cid 身份（issue #12）：创建 cid 时由控制面分配稳定的 cid_id，数据面记录派生副本。
--
-- 用户给的名字（cid）不是身份：删掉再注册同名 cid 会得到新的 cid_id，旧数据无法挂到新身份上。
ALTER TABLE client_namespace ADD COLUMN cid_id CHAR(36) NOT NULL DEFAULT '';

UPDATE client_namespace SET cid_id = UUID() WHERE cid_id = '';

ALTER TABLE client_namespace ADD UNIQUE KEY uk_client_namespace_cid_id (cid_id);
