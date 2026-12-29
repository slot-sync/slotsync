package top.bcw2.slotsync.oauth;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

/// JDBC persistence for RFC 8628 device authorizations. Only a SHA-256 hash of
/// the device_code is stored; user_code is the short, human-enterable lookup
/// key used by the authenticated approval page.
@Repository
public class DeviceAuthorizationRepository {
    public enum Status { PENDING, APPROVED, DENIED, CONSUMED }

    public record DeviceAuthorization(String id, String clientId, Set<String> requestedScopes, String policy,
            Status status, String principalName, Set<String> approvedScopes, Instant createdAt, Instant expiresAt,
            Instant lastPollAt) {
        public boolean isExpired(Instant now) {
            return !this.expiresAt.isAfter(now);
        }
    }

    private static final String COLUMNS = "id, client_id, requested_scopes, policy, status, principal_name, "
            + "approved_scopes, created_at, expires_at, last_poll_at";

    private final JdbcTemplate jdbc;

    public DeviceAuthorizationRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String deviceCodeHash, String userCode, String clientId, Set<String> scopes, String policy,
            Instant now, Instant expiresAt) {
        this.jdbc.update("INSERT INTO oauth_device_authorization (id, device_code_hash, user_code, client_id, "
                        + "requested_scopes, policy, status, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), deviceCodeHash, userCode, clientId, join(scopes), policy,
                Status.PENDING.name(), Timestamp.from(now), Timestamp.from(expiresAt));
    }

    public Optional<DeviceAuthorization> findByDeviceCodeHash(String hash) {
        return this.jdbc.query("SELECT " + COLUMNS + " FROM oauth_device_authorization WHERE device_code_hash = ?",
                this::mapRow, hash).stream().findFirst();
    }

    public Optional<DeviceAuthorization> findByUserCode(String userCode) {
        return this.jdbc.query("SELECT " + COLUMNS + " FROM oauth_device_authorization WHERE user_code = ?",
                this::mapRow, userCode).stream().findFirst();
    }

    public void attachPolicy(String id, String policy) {
        this.jdbc.update("UPDATE oauth_device_authorization SET policy = ? WHERE id = ?", policy, id);
    }

    public void recordPoll(String id, Instant now) {
        this.jdbc.update("UPDATE oauth_device_authorization SET last_poll_at = ? WHERE id = ?",
                Timestamp.from(now), id);
    }

    /// Approve/deny is conditional on PENDING, so two browser tabs cannot make
    /// conflicting decisions and a late approval cannot revive a denied code.
    public boolean decide(String id, Status status, String principalName, Set<String> scopes) {
        if (status != Status.APPROVED && status != Status.DENIED) {
            throw new IllegalArgumentException("not a device decision: " + status);
        }
        return this.jdbc.update("UPDATE oauth_device_authorization SET status = ?, principal_name = ?, "
                        + "approved_scopes = ? WHERE id = ? AND status = 'PENDING'",
                status.name(), principalName, scopes == null ? null : join(scopes), id) == 1;
    }

    /// A device_code is single-use: only one poller may exchange the approval.
    public boolean consume(String id) {
        return this.jdbc.update("UPDATE oauth_device_authorization SET status = 'CONSUMED' "
                + "WHERE id = ? AND status = 'APPROVED'", id) == 1;
    }

    public int deleteExpired(Instant before) {
        return this.jdbc.update("DELETE FROM oauth_device_authorization WHERE expires_at < ?", Timestamp.from(before));
    }

    private DeviceAuthorization mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new DeviceAuthorization(rs.getString("id"), rs.getString("client_id"),
                split(rs.getString("requested_scopes")), rs.getString("policy"),
                Status.valueOf(rs.getString("status")), rs.getString("principal_name"),
                split(rs.getString("approved_scopes")), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(), instant(rs.getTimestamp("last_poll_at")));
    }

    private static String join(Set<String> scopes) {
        return String.join(" ", scopes);
    }

    private static Set<String> split(String value) {
        if (!StringUtils.hasText(value)) return Set.of();
        return Set.copyOf(java.util.Arrays.asList(value.trim().split("\\s+")));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
