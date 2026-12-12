package top.bcw2.slotsync.cp.passkey;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/// passkey 凭证表访问（控制面库）。
@Repository
public class PasskeyCredentialRepository {

    private static final String SELECT_COLUMNS = "SELECT credential_id, user_id, label, public_key, algorithm, "
            + "sign_count, transports, created_at, last_used_at FROM passkey_credential ";

    private static final RowMapper<PasskeyCredential> ROW_MAPPER = (rs, rowNum) -> new PasskeyCredential(
            rs.getString("credential_id"),
            rs.getString("user_id"),
            rs.getString("label"),
            rs.getString("public_key"),
            rs.getInt("algorithm"),
            rs.getLong("sign_count"),
            rs.getString("transports"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("last_used_at")));

    private final JdbcTemplate jdbc;

    public PasskeyCredentialRepository(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<PasskeyCredential> findByUser(String userId) {
        return jdbc.query(SELECT_COLUMNS + "WHERE user_id = ? ORDER BY created_at", ROW_MAPPER, userId);
    }

    public Optional<PasskeyCredential> findById(String credentialId) {
        return jdbc.query(SELECT_COLUMNS + "WHERE credential_id = ?", ROW_MAPPER, credentialId)
                .stream().findFirst();
    }

    public void insert(PasskeyCredential credential) {
        jdbc.update("INSERT INTO passkey_credential (credential_id, user_id, label, public_key, algorithm, "
                        + "sign_count, transports, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                credential.credentialId(), credential.userId(), credential.label(), credential.publicKey(),
                credential.algorithm(), credential.signCount(), credential.transports(),
                Timestamp.from(credential.createdAt()));
    }

    /// 登录成功后更新计数器与最近使用时间（克隆检测依赖计数器单调递增）。
    public void touch(String credentialId, long signCount, Instant lastUsedAt) {
        jdbc.update("UPDATE passkey_credential SET sign_count = ?, last_used_at = ? WHERE credential_id = ?",
                signCount, Timestamp.from(lastUsedAt), credentialId);
    }

    public boolean delete(String credentialId, String userId) {
        return jdbc.update("DELETE FROM passkey_credential WHERE credential_id = ? AND user_id = ?",
                credentialId, userId) > 0;
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}