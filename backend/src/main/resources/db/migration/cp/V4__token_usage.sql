-- 令牌「最后使用」时间。
--
-- access token 被资源服务器 introspect 成功即视为「使用了一次」；
-- 数据面的每个请求都会 introspect，因此这里是 token 是否还在被使用的唯一可靠信号。
--
-- 单独建表而不是给 oauth2_authorization 加列：那张表是 SAS 官方 schema，
-- 本项目的额外字段不混进去（官方 schema 变更会在 SAS 升级时冲突）。
-- 一行 = 一个 authorization（与 oauth2_authorization.id 一一对应）。
CREATE TABLE token_usage (
    authorization_id varchar(100) NOT NULL,
    last_used_at timestamp(6) NOT NULL,
    PRIMARY KEY (authorization_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
