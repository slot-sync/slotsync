-- 保留扫描进度（每个 cid 一行）：cron 与懒扫描共享同一个时钟。
--
-- 放在数据面库，因为它描述的是数据面的内容（"这个 cid 上一次扫描是什么时候"）。
-- 持久化而非内存：重启不能把所有 cid 都当成"从未扫过"而全部重扫。
CREATE TABLE retention_scan_state (
    user_id         VARCHAR(64)  NOT NULL,
    cid             VARCHAR(128) NOT NULL,
    last_scanned_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (user_id, cid)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
