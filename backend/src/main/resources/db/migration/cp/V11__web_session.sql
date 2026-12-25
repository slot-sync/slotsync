-- 控制面持久化 WebUI 会话（issue #51）。
--
-- 会话以控制面库为唯一事实来源：网关只下发一个独立的 HttpOnly Cookie，
-- 库里存的是 token 的 SHA-256（与 access token / 一次性令牌同口径），
-- 多实例共享同一张表，任意实例都能识别登录态、列出并踢出会话。
-- 到期行由 SessionService 的定时清理任务删除（不依赖外部事件或容器会话过期）。
CREATE TABLE web_session (
    id varchar(64) NOT NULL,
    user_id varchar(64) NOT NULL,
    created_at timestamp(6) NOT NULL,
    last_used_at timestamp(6) NOT NULL,
    expires_at timestamp(6) NOT NULL,
    user_agent varchar(512) NULL,
    PRIMARY KEY (id),
    KEY idx_web_session_user (user_id, created_at),
    KEY idx_web_session_expires (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
