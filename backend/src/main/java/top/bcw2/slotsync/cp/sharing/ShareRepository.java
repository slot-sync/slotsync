package top.bcw2.slotsync.cp.sharing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import top.bcw2.slotsync.common.Timestamps;

/// Durable, request-time sharing grants and their audit trail. Grants are deliberately
/// read on every data-plane request: deleting a row revokes access immediately,
/// independently of OAuth token expiry.
@Repository
public class ShareRepository {
    public record Share(String id, String ownerId, String ownerEmail, String cid, String granteeId,
            String granteeEmail, String clientId, String sidPrefix, boolean canRead, boolean canWrite,
            boolean canDelete, String createdAt) {
    }

    public record AccessGrant(String ownerId, String clientId, String sidPrefix, boolean canRead,
            boolean canWrite, boolean canDelete) {
        public boolean allows(Permission permission) {
            return switch (permission) {
                case READ -> this.canRead;
                case WRITE -> this.canWrite;
                case DELETE -> this.canDelete;
            };
        }
    }

    public enum Permission { READ, WRITE, DELETE }

    public record Audit(String id, String action, String actorId, String ownerId, String cid,
            String granteeId, String clientId, String sid, Long version, Long incarnation, String createdAt) {
    }

    private static final String SHARE_COLUMNS = "s.id, s.owner_id, o.email AS owner_email, s.cid, "
            + "s.grantee_id, g.email AS grantee_email, s.client_id, s.sid_prefix, s.can_read, "
            + "s.can_write, s.can_delete, s.created_at ";

    private final JdbcTemplate jdbc;

    public ShareRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Share> outgoing(String ownerId, String cid) {
        return this.jdbc.query("SELECT " + SHARE_COLUMNS + "FROM cid_share s "
                        + "JOIN app_user o ON o.id = s.owner_id JOIN app_user g ON g.id = s.grantee_id "
                        + "WHERE s.owner_id = ? AND s.cid = ? ORDER BY s.created_at, s.id",
                this::share, ownerId, cid);
    }

    public List<Share> incoming(String granteeId) {
        return this.jdbc.query("SELECT " + SHARE_COLUMNS + "FROM cid_share s "
                        + "JOIN app_user o ON o.id = s.owner_id JOIN app_user g ON g.id = s.grantee_id "
                        + "JOIN client_namespace n ON n.user_id = s.owner_id AND n.cid = s.cid "
                        + "WHERE s.grantee_id = ? ORDER BY s.cid, o.email, s.sid_prefix, s.client_id",
                this::share, granteeId);
    }

    public Optional<Share> findOwned(String id, String ownerId, String cid) {
        return this.jdbc.query("SELECT " + SHARE_COLUMNS + "FROM cid_share s "
                        + "JOIN app_user o ON o.id = s.owner_id JOIN app_user g ON g.id = s.grantee_id "
                        + "WHERE s.id = ? AND s.owner_id = ? AND s.cid = ?", this::share, id, ownerId, cid)
                .stream().findFirst();
    }

    public void insert(String id, String ownerId, String cid, String granteeId, String clientId,
            String sidPrefix, boolean read, boolean write, boolean delete, Instant now) {
        this.jdbc.update("INSERT INTO cid_share (id, owner_id, cid, grantee_id, client_id, sid_prefix, "
                        + "can_read, can_write, can_delete, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, ownerId, cid, granteeId, clientId, sidPrefix, read, write, delete,
                Timestamp.from(now), Timestamp.from(now));
    }

    public void update(String ownerId, String cid, String granteeId, String clientId, String sidPrefix,
            boolean read, boolean write, boolean delete, Instant now) {
        this.jdbc.update("UPDATE cid_share SET can_read = ?, can_write = ?, can_delete = ?, updated_at = ? "
                        + "WHERE owner_id = ? AND cid = ? AND grantee_id = ? AND client_id = ? AND sid_prefix = ?",
                read, write, delete, Timestamp.from(now), ownerId, cid, granteeId, clientId, sidPrefix);
    }

    public boolean delete(String id, String ownerId, String cid) {
        return this.jdbc.update("DELETE FROM cid_share WHERE id = ? AND owner_id = ? AND cid = ?",
                id, ownerId, cid) == 1;
    }

    /// Candidate grants for the authenticated principal. A null client means a
    /// WebUI/session request and therefore only unrestricted (client_id='') grants.
    public List<AccessGrant> access(String granteeId, String clientId, String cid, Permission permission) {
        String column = switch (permission) {
            case READ -> "can_read";
            case WRITE -> "can_write";
            case DELETE -> "can_delete";
        };
        String sql = "SELECT s.owner_id, s.client_id, s.sid_prefix, s.can_read, s.can_write, s.can_delete "
                + "FROM cid_share s JOIN client_namespace n ON n.user_id = s.owner_id AND n.cid = s.cid "
                + "WHERE s.grantee_id = ? AND s.cid = ? AND s." + column + " = true ";
        Object[] args;
        if (clientId == null) {
            sql += "AND s.client_id = ''";
            args = new Object[] {granteeId, cid};
        } else {
            sql += "AND (s.client_id = '' OR s.client_id = ?)";
            args = new Object[] {granteeId, cid, clientId};
        }
        return this.jdbc.query(sql, (rs, rowNum) -> new AccessGrant(rs.getString("owner_id"),
                rs.getString("client_id"), rs.getString("sid_prefix"), rs.getBoolean("can_read"),
                rs.getBoolean("can_write"), rs.getBoolean("can_delete")), args);
    }

    public void audit(String action, String actorId, String ownerId, String cid, String granteeId,
            String clientId, String sid, Long version, Long incarnation) {
        this.jdbc.update("INSERT INTO sharing_audit (id, action, actor_id, owner_id, cid, grantee_id, "
                        + "client_id, sid, version, incarnation, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID().toString(), action, actorId, ownerId, cid, granteeId, clientId,
                sid, version, incarnation, Timestamp.from(Instant.now()));
    }

    public List<Audit> audit(String ownerId, String cid, int limit) {
        return this.jdbc.query("SELECT id, action, actor_id, owner_id, cid, grantee_id, client_id, sid, "
                        + "version, incarnation, created_at FROM sharing_audit WHERE owner_id = ? AND cid = ? "
                        + "ORDER BY created_at DESC, id DESC LIMIT ?", this::auditRow, ownerId, cid, limit);
    }

    private Share share(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Share(rs.getString("id"), rs.getString("owner_id"), rs.getString("owner_email"),
                rs.getString("cid"), rs.getString("grantee_id"), rs.getString("grantee_email"),
                rs.getString("client_id"), rs.getString("sid_prefix"), rs.getBoolean("can_read"),
                rs.getBoolean("can_write"), rs.getBoolean("can_delete"),
                Timestamps.format(rs.getTimestamp("created_at").toInstant()));
    }

    private Audit auditRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Audit(rs.getString("id"), rs.getString("action"), rs.getString("actor_id"),
                rs.getString("owner_id"), rs.getString("cid"), rs.getString("grantee_id"),
                rs.getString("client_id"), rs.getString("sid"), rs.getObject("version", Long.class),
                rs.getObject("incarnation", Long.class),
                Timestamps.format(rs.getTimestamp("created_at").toInstant()));
    }
}
