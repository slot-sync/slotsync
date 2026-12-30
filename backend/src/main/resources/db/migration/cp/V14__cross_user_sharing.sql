CREATE TABLE cid_share (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL,
    cid VARCHAR(128) NOT NULL,
    grantee_id VARCHAR(64) NOT NULL,
    client_id VARCHAR(255) NOT NULL DEFAULT '',
    sid_prefix VARCHAR(128) NOT NULL DEFAULT '',
    can_read BOOLEAN NOT NULL,
    can_write BOOLEAN NOT NULL,
    can_delete BOOLEAN NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    UNIQUE (owner_id, cid, grantee_id, client_id, sid_prefix)
);

CREATE INDEX idx_cid_share_grantee ON cid_share (grantee_id, cid, client_id);
CREATE INDEX idx_cid_share_owner ON cid_share (owner_id, cid);

CREATE TABLE sharing_audit (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    action VARCHAR(16) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    cid VARCHAR(128) NOT NULL,
    grantee_id VARCHAR(64) NULL,
    client_id VARCHAR(255) NULL,
    sid VARCHAR(128) NULL,
    version BIGINT NULL,
    incarnation BIGINT NULL,
    created_at TIMESTAMP NOT NULL
);

CREATE INDEX idx_sharing_audit_owner ON sharing_audit (owner_id, cid, created_at);
CREATE INDEX idx_sharing_audit_actor ON sharing_audit (actor_id, created_at);
