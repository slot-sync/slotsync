CREATE TABLE oauth_device_authorization (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    device_code_hash VARCHAR(64) NOT NULL UNIQUE,
    user_code VARCHAR(16) NOT NULL UNIQUE,
    client_id VARCHAR(255) NOT NULL,
    requested_scopes TEXT NOT NULL,
    policy TEXT NULL,
    status VARCHAR(16) NOT NULL,
    principal_name VARCHAR(255) NULL,
    approved_scopes TEXT NULL,
    created_at TIMESTAMP NOT NULL,
    expires_at TIMESTAMP NOT NULL,
    last_poll_at TIMESTAMP NULL
);

CREATE INDEX idx_oauth_device_expiry ON oauth_device_authorization (expires_at, status);
