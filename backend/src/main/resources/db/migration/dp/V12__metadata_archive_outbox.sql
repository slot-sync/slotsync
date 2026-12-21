-- 元数据归档 outbox（issue #72 review）。
--
-- GC 在删除数据库行的同一事务里只写 outbox（纯 SQL），提交后再由 GC 在事务外
-- 消费：DELETION 事件追加到热日志，PURGE 事件清理该身份的历史归档。
-- 这样事务回滚不会留下磁盘上的幽灵记录，慢速文件重写也不再持有 cid_liveness 行锁。
-- 消费成功后按 event_id 删除整组事件；失败则保留，下一轮按 id 顺序重试。
CREATE TABLE metadata_archive_outbox (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_id    CHAR(36)     NOT NULL,
    kind        VARCHAR(16)  NOT NULL,
    user_id     VARCHAR(64)  NOT NULL,
    cid         VARCHAR(128) NOT NULL,
    sid         VARCHAR(128) NULL,
    version     BIGINT       NULL,
    incarnation BIGINT       NULL,
    size        BIGINT       NULL,
    updated_at  TIMESTAMP(6) NULL,
    archived_at TIMESTAMP(6) NOT NULL,
    created_at  TIMESTAMP(6) NOT NULL,
    KEY idx_archive_outbox_event (event_id, id),
    KEY idx_archive_outbox_order (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
