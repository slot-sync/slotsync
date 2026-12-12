-- 删除墓碑链退役（issue #12）。
--
-- 墓碑靠「GC 清完再删墓碑」闭合删除链，但协议层没有「迟到写入一定会被检查到」的上界：
-- 写在墓碑删除之后落库就会变成永远无人认领的孤儿。
--
-- 替代方案是数据面 liveness：dp 的 cid_liveness 记录 cid_id（cp 注册时分配），
-- GC 枚举 dp 身份并逐个问 cp「这个 cid_id 还在吗」，不再依赖 cp 写入墓碑。
--
-- 单向迁移：迁移后不再回滚。cp 侧只删表，没有数据需要回填。
DROP TABLE IF EXISTS deletion_tombstone;
