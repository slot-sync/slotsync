-- cp schema 迁移骨架（2a）：只证明两套 Flyway 历史在同一实例上不互相污染。
-- 真实表结构归 W2（账号/OAuth/策略，control-plane-v1.md）。
CREATE TABLE cp_init_placeholder (id INT PRIMARY KEY);