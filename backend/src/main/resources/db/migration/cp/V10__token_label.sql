-- 授权记录的设备标识（issue #32 的 label 采集与持久化）。
--
-- control-plane-v1.md 的 `GET /cp/v1/tokens` 一直返回 `label`（设备标识、可为 null），
-- 但服务端没有任何来源，恒为 null。现在口径定了：客户端在每个请求的 User-Agent 里带
-- 自己按 UA 规范组装的设备串，token 颁发（POST /oauth2/token）那一次请求的 UA 就是
-- 这条授权记录的 label，刷新时按新请求重新冻结。
--
-- 与 V4 的 token_usage 同一模式：一条授权记录一份额外元数据，单独建表，不给
-- oauth2_authorization 加列（官方 schema 跟着 SAS 升级走，加列会冲突）。
--
-- label 是展示用途，不参与任何鉴权：服务端原样保存（只做空白规整与截断），不解析。
CREATE TABLE token_label (
    authorization_id varchar(100) NOT NULL,
    label varchar(255) NOT NULL,
    frozen_at timestamp(6) NOT NULL,
    PRIMARY KEY (authorization_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
