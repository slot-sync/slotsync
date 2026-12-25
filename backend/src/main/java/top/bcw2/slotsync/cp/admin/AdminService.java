package top.bcw2.slotsync.cp.admin;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.common.Timestamps;
import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.oauth.DynamicQuotaLimits;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.oauth.UserByteUsage;

/// 实例管理（issue #36）：管理员身份、运行时参数、cid 级配额、以及从数据库字节全量重算。
///
/// 本类只做数据与规则；「只有管理员能到达」由 SecurityConfig 在 `/cp/v1/admin/**` 上强制。
@Service
public class AdminService {

    /// 面板可改的实例参数：今天只存在于 yaml、且属于「管理员可在运行时调整」的配额上限。
    public static final List<String> SETTING_KEYS = List.of(
            DynamicQuotaLimits.KEY_MAX_OBJECT_BYTES,
            DynamicQuotaLimits.KEY_MAX_USER_BYTES,
            DynamicQuotaLimits.KEY_MAX_CID_BYTES);

    private final JdbcTemplate jdbc;
    private final JdbcTemplate dpJdbc;
    private final UserRepository users;
    private final UserByteUsage usage;
    private final QuotaProperties defaults;
    private final DynamicQuotaLimits limits;
    private final TransactionTemplate cpTransactionTemplate;
    private final ObjectMapper objectMapper;

    public AdminService(@Qualifier("cpJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("dpJdbcTemplate") JdbcTemplate dpJdbc,
            UserRepository users, UserByteUsage usage, QuotaProperties defaults,
            DynamicQuotaLimits limits, TransactionTemplate cpTransactionTemplate,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.dpJdbc = dpJdbc;
        this.users = users;
        this.usage = usage;
        this.defaults = defaults;
        this.limits = limits;
        this.cpTransactionTemplate = cpTransactionTemplate;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ users / roles

    public Map<String, Object> listUsers() {
        long defaultUser = this.limits.defaultMaxUserBytes();
        List<Map<String, Object>> items = this.jdbc.query(
                "SELECT u.id, u.email, u.created_at, u.is_admin, q.max_user_bytes AS quota_override "
                        + "FROM app_user u LEFT JOIN user_quota q ON q.user_id = u.id "
                        + "ORDER BY u.created_at ASC, u.id ASC",
                (rs, rowNum) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    String userId = rs.getString("id");
                    Long override = rs.getObject("quota_override", Long.class);
                    item.put("user_id", userId);
                    item.put("email", rs.getString("email"));
                    item.put("created_at", Timestamps.format(rs.getTimestamp("created_at").toInstant()));
                    item.put("is_admin", rs.getBoolean("is_admin"));
                    item.put("used_bytes", this.usage.usedBytes(userId));
                    item.put("quota_bytes", override == null ? defaultUser : override);
                    item.put("quota_override_bytes", override);
                    item.put("default_quota_bytes", defaultUser);
                    return item;
                });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", items);
        out.put("total", items.size());
        return out;
    }

    public Map<String, Object> setAdmin(String targetId, Boolean admin) {
        if (admin == null) {
            throw ApiException.invalid("admin is required");
        }
        UserRow target = requireUser(targetId);
        this.cpTransactionTemplate.executeWithoutResult(status -> {
            if (!admin) {
                ensureRemovalKeepsAdmin(targetId);
            }
            this.users.updateAdmin(targetId, admin);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", target.id());
        out.put("is_admin", admin);
        return out;
    }

    // ------------------------------------------------------------------ quota overrides

    public Map<String, Object> setUserQuota(String targetId, Long maxUserBytes) {
        requireUser(targetId);
        requireNonNegative(maxUserBytes, "max_user_bytes");
        Instant now = Instant.now();
        if (maxUserBytes == null) {
            this.jdbc.update("DELETE FROM user_quota WHERE user_id = ?", targetId);
        } else {
            this.jdbc.update(
                    "INSERT INTO user_quota (user_id, max_user_bytes, updated_at) VALUES (?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE max_user_bytes = ?, updated_at = ?",
                    targetId, maxUserBytes, Timestamp.from(now), maxUserBytes, Timestamp.from(now));
        }
        long defaultUser = this.limits.defaultMaxUserBytes();
        long effective = this.limits.maxUserBytes(targetId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", targetId);
        out.put("quota_bytes", effective);
        out.put("quota_override_bytes", maxUserBytes);
        out.put("default_quota_bytes", defaultUser);
        return out;
    }

    public Map<String, Object> listCids(String userId) {
        requireUser(userId);
        long defaultCid = this.limits.defaultMaxCidBytes();
        List<Map<String, Object>> items = this.jdbc.query(
                "SELECT c.cid, q.max_cid_bytes AS quota_override FROM client_namespace c "
                        + "LEFT JOIN cid_quota q ON q.user_id = c.user_id AND q.cid = c.cid "
                        + "WHERE c.user_id = ? ORDER BY c.cid ASC",
                (rs, rowNum) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    String cid = rs.getString("cid");
                    Long override = rs.getObject("quota_override", Long.class);
                    item.put("cid", cid);
                    item.put("used_bytes", this.usage.usedCidBytes(userId, cid));
                    item.put("quota_bytes", override == null ? defaultCid : override);
                    item.put("quota_override_bytes", override);
                    item.put("default_quota_bytes", defaultCid);
                    return item;
                }, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("cids", items);
        out.put("total", items.size());
        return out;
    }

    public Map<String, Object> setCidQuota(String userId, String cid, Long maxCidBytes) {
        requireUser(userId);
        requireNonNegative(maxCidBytes, "max_cid_bytes");
        List<Integer> existing = this.jdbc.queryForList(
                "SELECT 1 FROM client_namespace WHERE user_id = ? AND cid = ?", Integer.class, userId, cid);
        if (existing.isEmpty()) {
            throw ApiException.notFound("cid does not exist");
        }
        Instant now = Instant.now();
        if (maxCidBytes == null) {
            this.jdbc.update("DELETE FROM cid_quota WHERE user_id = ? AND cid = ?", userId, cid);
        } else {
            this.jdbc.update(
                    "INSERT INTO cid_quota (user_id, cid, max_cid_bytes, updated_at) VALUES (?, ?, ?, ?) "
                            + "ON DUPLICATE KEY UPDATE max_cid_bytes = ?, updated_at = ?",
                    userId, cid, maxCidBytes, Timestamp.from(now), maxCidBytes, Timestamp.from(now));
        }
        long defaultCid = this.limits.defaultMaxCidBytes();
        long effective = this.limits.maxCidBytes(userId, cid);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("cid", cid);
        out.put("quota_bytes", effective);
        out.put("quota_override_bytes", maxCidBytes);
        out.put("default_quota_bytes", defaultCid);
        return out;
    }

    // ------------------------------------------------------------------ instance settings

    public Map<String, Object> settings() {
        Map<String, Long> overrides = new LinkedHashMap<>();
        this.jdbc.query("SELECT setting_key, setting_value FROM instance_setting",
                rs -> {
                    overrides.put(rs.getString("setting_key"), rs.getLong("setting_value"));
                });
        List<Map<String, Object>> items = new ArrayList<>();
        for (String key : SETTING_KEYS) {
            long defaultValue = switch (key) {
                case DynamicQuotaLimits.KEY_MAX_OBJECT_BYTES -> this.defaults.getMaxObjectBytes();
                case DynamicQuotaLimits.KEY_MAX_USER_BYTES -> this.defaults.getMaxUserBytes();
                default -> this.defaults.getMaxCidBytes();
            };
            Long override = overrides.get(key);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("value", override == null ? defaultValue : override);
            item.put("default_value", defaultValue);
            item.put("overridden", override != null);
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settings", items);
        return out;
    }

    public Map<String, Object> updateSettings(Map<String, Object> changes) {
        if (changes == null) {
            throw ApiException.invalid("settings body is required");
        }
        Map<String, Long> parsed = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map.Entry<String, Object> entry : changes.entrySet()) {
            String key = entry.getKey();
            if (!SETTING_KEYS.contains(key)) {
                throw ApiException.invalid("unknown setting: " + key);
            }
            if (!seen.add(key)) {
                throw ApiException.invalid("duplicate setting: " + key);
            }
            Object raw = entry.getValue();
            if (raw == null) {
                parsed.put(key, null);
                continue;
            }
            if (!(raw instanceof Number)) {
                throw ApiException.invalid(key + " must be a positive integer");
            }
            long value;
            try {
                value = Long.parseLong(String.valueOf(raw));
            } catch (NumberFormatException e) {
                throw ApiException.invalid(key + " must be a positive integer");
            }
            if (value <= 0) {
                throw ApiException.invalid(key + " must be a positive integer");
            }
            parsed.put(key, value);
        }
        Instant now = Instant.now();
        this.cpTransactionTemplate.executeWithoutResult(status -> {
            for (Map.Entry<String, Long> entry : parsed.entrySet()) {
                if (entry.getValue() == null) {
                    this.jdbc.update("DELETE FROM instance_setting WHERE setting_key = ?", entry.getKey());
                } else {
                    this.jdbc.update(
                            "INSERT INTO instance_setting (setting_key, setting_value, updated_at) VALUES (?, ?, ?) "
                                    + "ON DUPLICATE KEY UPDATE setting_value = ?, updated_at = ?",
                            entry.getKey(), entry.getValue(), Timestamp.from(now),
                            entry.getValue(), Timestamp.from(now));
                }
            }
        });
        return settings();
    }

    // ------------------------------------------------------------------ calibration

    /// 从数据面 `slot_version` 的**实际存储字节**全量重算（只排除已回收的 content）。
    ///
    /// 与配额口径一致（含已停用 incarnation / 已删除但尚未回收的行），所以 GC 未收敛时
    /// 得到的是真实占用上界，而不是最终可回收后的下界。
    public Map<String, Object> calibrate(String requestedBy) {
        Instant now = Instant.now();
        List<UserRow> accounts = this.jdbc.query(
                "SELECT id, email, created_at, is_admin FROM app_user ORDER BY created_at ASC, id ASC",
                (rs, rowNum) -> new UserRow(rs.getString("id"), rs.getString("email"),
                        rs.getBoolean("is_admin")));
        Long globalRaw = this.dpJdbc.queryForObject(
                "SELECT COALESCE(SUM(stored_size), 0) FROM slot_version WHERE content_reclaimed = 0",
                Long.class);
        long globalBytes = globalRaw == null ? 0L : globalRaw;

        List<Map<String, Object>> reportUsers = new ArrayList<>();
        long totalBytes = 0L;
        long previousTotal = 0L;
        for (UserRow account : accounts) {
            long usedBytes = rawUserBytes(account.id());
            long previous = this.usage.usedBytes(account.id());
            totalBytes += usedBytes;
            previousTotal += previous;

            List<Map<String, Object>> cids = new ArrayList<>();
            this.dpJdbc.query(
                    "SELECT cid, COALESCE(SUM(stored_size), 0) AS bytes FROM slot_version "
                            + "WHERE user_id = ? AND content_reclaimed = 0 GROUP BY cid ORDER BY cid ASC",
                    rs -> {
                        Map<String, Object> cidItem = new LinkedHashMap<>();
                        cidItem.put("cid", rs.getString("cid"));
                        cidItem.put("bytes", rs.getLong("bytes"));
                        cids.add(cidItem);
                    }, account.id());

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("user_id", account.id());
            item.put("email", account.email());
            item.put("is_admin", account.admin());
            item.put("used_bytes", usedBytes);
            item.put("previous_used_bytes", previous);
            item.put("drift_bytes", usedBytes - previous);
            item.put("cids", cids);
            reportUsers.add(item);
        }

        String id = UUID.randomUUID().toString();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("id", id);
        report.put("created_at", Timestamps.format(now));
        report.put("requested_by", requestedBy);
        report.put("total_bytes", totalBytes);
        report.put("previous_total_bytes", previousTotal);
        report.put("drift_bytes", totalBytes - previousTotal);
        report.put("orphan_bytes", globalBytes - totalBytes);
        report.put("users", reportUsers);
        report.put("note", "已用量从数据面 slot_version 的实际存储字节重算（含已删除但尚未回收的数据）；"
                + "校准值是真实占用的上界，GC 收敛后才精确。");
        String json = this.objectMapper.writeValueAsString(report);
        this.jdbc.update("INSERT INTO calibration_run (id, created_at, requested_by, report_json) "
                + "VALUES (?, ?, ?, ?)", id, Timestamp.from(now), requestedBy, json);
        return report;
    }

    public Map<String, Object> latestCalibration() {
        List<String> rows = this.jdbc.query(
                "SELECT report_json FROM calibration_run ORDER BY created_at DESC, id DESC LIMIT 1",
                (rs, rowNum) -> rs.getString(1));
        if (rows.isEmpty()) {
            return null;
        }
        return this.objectMapper.readValue(rows.get(0), new TypeReference<Map<String, Object>>() {
        });
    }

    private long rawUserBytes(String userId) {
        Long value = this.dpJdbc.queryForObject(
                "SELECT COALESCE(SUM(stored_size), 0) FROM slot_version "
                        + "WHERE user_id = ? AND content_reclaimed = 0", Long.class, userId);
        return value == null ? 0L : value;
    }

    // ------------------------------------------------------------------ account lifecycle hooks

    /// 删除账号或取消管理员之前调用：必须仍在控制面事务内，保证至少保留一位管理员。
    ///
    /// `lockAdminIds` 是当前读（`FOR UPDATE`），并发降级/删除会串行化，不会两边都以为还有别人。
    public void ensureRemovalKeepsAdmin(String targetId) {
        List<String> adminIds = this.users.lockAdminIds();
        if (adminIds.contains(targetId) && adminIds.size() <= 1) {
            throw ApiException.conflict("cannot remove or demote the last admin of this instance");
        }
    }

    /// 删除账号时同事务清掉该用户的配额覆盖。
    public void purgeUserQuota(String userId) {
        this.jdbc.update("DELETE FROM user_quota WHERE user_id = ?", userId);
        this.jdbc.update("DELETE FROM cid_quota WHERE user_id = ?", userId);
    }

    private UserRow requireUser(String userId) {
        List<UserRow> rows = this.jdbc.query(
                "SELECT id, email, created_at, is_admin FROM app_user WHERE id = ?",
                (rs, rowNum) -> new UserRow(rs.getString("id"), rs.getString("email"),
                        rs.getBoolean("is_admin")), userId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("user does not exist");
        }
        return rows.get(0);
    }

    private static void requireNonNegative(Long value, String field) {
        if (value != null && value < 0) {
            throw ApiException.invalid(field + " must be a non-negative integer or null");
        }
    }

    private record UserRow(String id, String email, boolean admin) {
    }
}
