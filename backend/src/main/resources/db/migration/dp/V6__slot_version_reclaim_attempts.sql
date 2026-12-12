-- 回收守卫的重试记录（issue #18）：物化依赖 delta 后超配额时，checkpoint 保留、事务回滚，
-- 记下尝试次数与最后错误，供下一轮扫描参考。
ALTER TABLE slot_version
    ADD COLUMN reclaim_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN reclaim_last_error VARCHAR(255) NULL;
