-- 动态注册的 OAuth client（RFC 7591，issue #32）。
--
-- 之前 client 只有 yaml 静态配置（slotsync.oauth.clients[]），加一个要改配置再重启；
-- CLI 之类的第三方进程得自己注册，就必须有个落库的地方。yaml 那条路径不动：它仍然是
-- 运维口径的「谁可以发起授权码 + PKCE」，本表只存动态注册出来的 client。
--
-- 不用 SAS 官方的 oauth2_registered_client：那张表是给 JdbcRegisteredClientRepository
-- 用的（PostgreSQL 风格 DDL，client_settings/token_settings 存 Jackson 序列化串，
-- client_secret 存哈希），而本项目全部是 public client（无 secret）、且要额外存 scope
-- 模板。理由与 V4 相同——本项目自己的字段单独建表，不混进官方 schema。
CREATE TABLE oauth_client (
    id varchar(100) NOT NULL,
    client_id varchar(100) NOT NULL,
    client_id_issued_at timestamp(6) NOT NULL,
    client_name varchar(200) NOT NULL,
    -- 回调地址与授权类型按空格分隔：两者都不含空格（URI 里的空格必须百分号编码）。
    redirect_uris varchar(2000) NOT NULL,
    authorization_grant_types varchar(255) NOT NULL,
    -- RFC 7591 的 scope 字段：本项目的权限点按 cid 动态申请，注册时只能声明模板
    -- （cid 段允许 `*` 通配，见 ScopeTemplate）。空串 = 明确登记成空模板（一个 cid
    -- 权限点都申请不到）；不受模板约束的只有 yaml 静态 client（它的 client 不在本表，
    -- 由 ScopeTemplate 按「有没有这个 setting」区分）。
    scope_template varchar(1000) NOT NULL DEFAULT '',
    require_proof_key boolean NOT NULL DEFAULT true,
    require_authorization_consent boolean NOT NULL DEFAULT true,
    registered_at timestamp(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_oauth_client_client_id (client_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
