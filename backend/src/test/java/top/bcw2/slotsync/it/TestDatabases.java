package top.bcw2.slotsync.it;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.storage.JdbcSlotStorage;
import top.bcw2.slotsync.storage.LivenessStore;

/// 真实 MySQL/MariaDB 的测试库（issue #12 的 A/B/C/E 需要真事务、真外键、真并发）。
///
/// 没有这个环境变量时整类测试跳过（`@EnabledIfEnvironmentVariable`）：
/// 本地跑之前先导出 `SLOTSYNC_TEST_MYSQL_URL=jdbc:mysql://127.0.0.1:3306`
/// （root 无密码；CI 用 service container 的 root 密码）。
///
/// 每个实例随机建两个 schema，测试结束整体 drop，不碰开发库 `slotsync_dp`/`slotsync_cp`。
public final class TestDatabases implements AutoCloseable {

    public static final String URL_ENV = "SLOTSYNC_TEST_MYSQL_URL";

    private static final String USER_ENV = "SLOTSYNC_TEST_MYSQL_USER";

    private static final String PASSWORD_ENV = "SLOTSYNC_TEST_MYSQL_PASSWORD";

    private final String serverUrl;

    private final String user;

    private final String password;

    private final String cpSchema;

    private final String dpSchema;

    private final HikariDataSource admin;

    private final HikariDataSource cpDataSource;

    private final HikariDataSource dpDataSource;

    private final JdbcTemplate cpJdbc;

    private final JdbcTemplate dpJdbc;

    private final TransactionTemplate cpTx;

    private final TransactionTemplate dpTx;

    private TestDatabases() {
        this.serverUrl = requireEnv(URL_ENV);
        this.user = envOrDefault(USER_ENV, "root");
        this.password = envOrDefault(PASSWORD_ENV, "");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        this.cpSchema = "slotsync_it_cp_" + suffix;
        this.dpSchema = "slotsync_it_dp_" + suffix;

        this.admin = dataSource("it-admin", this.serverUrl + "/mysql", 1);
        JdbcTemplate adminJdbc = new JdbcTemplate(this.admin);
        adminJdbc.execute("CREATE DATABASE `" + this.cpSchema + "` CHARACTER SET utf8mb4");
        adminJdbc.execute("CREATE DATABASE `" + this.dpSchema + "` CHARACTER SET utf8mb4");

        this.cpDataSource = dataSource("it-cp", this.serverUrl + "/" + this.cpSchema, 8);
        this.dpDataSource = dataSource("it-dp", this.serverUrl + "/" + this.dpSchema, 8);
        this.cpJdbc = new JdbcTemplate(this.cpDataSource);
        this.dpJdbc = new JdbcTemplate(this.dpDataSource);
        this.cpTx = new TransactionTemplate(new DataSourceTransactionManager(this.cpDataSource));
        this.dpTx = new TransactionTemplate(new DataSourceTransactionManager(this.dpDataSource));
    }

    public static TestDatabases create() {
        return new TestDatabases();
    }

    /// 建两个空 schema（不跑迁移）；E 迁移测试需要自己控制 Flyway 的 target。
    public static TestDatabases empty() {
        return create();
    }

    public void migrateCp() {
        flyway(this.cpDataSource, "db/migration/cp", "flyway_schema_history_cp", null).migrate();
    }

    public void migrateCp(String target) {
        flyway(this.cpDataSource, "db/migration/cp", "flyway_schema_history_cp", target).migrate();
    }

    public void migrateDp() {
        flyway(this.dpDataSource, "db/migration/dp", "flyway_schema_history_dp", null).migrate();
    }

    public void migrateDp(String target) {
        flyway(this.dpDataSource, "db/migration/dp", "flyway_schema_history_dp", target).migrate();
    }

    private static Flyway flyway(HikariDataSource dataSource, String location, String table, String target) {
        var configuration = Flyway.configure()
                .dataSource(dataSource)
                .locations(location)
                .table(table);
        if (target != null) {
            configuration = configuration.target(target);
        }
        return configuration.load();
    }

    private HikariDataSource dataSource(String name, String url, int poolSize) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(this.user);
        dataSource.setPassword(this.password);
        dataSource.setPoolName(name);
        dataSource.setMaximumPoolSize(poolSize);
        dataSource.setConnectionTimeout(10_000);
        return dataSource;
    }

    public JdbcTemplate cp() {
        return this.cpJdbc;
    }

    public JdbcTemplate dp() {
        return this.dpJdbc;
    }

    public TransactionTemplate cpTx() {
        return this.cpTx;
    }

    public TransactionTemplate dpTx() {
        return this.dpTx;
    }

    public LivenessStore liveness() {
        return new LivenessStore(this.dpJdbc);
    }

    /// 生产口径的存储实现（不走 Redis，测试直接看库）。
    public JdbcSlotStorage storage() {
        QuotaProperties quota = new QuotaProperties();
        quota.setMaxUserBytes(64L * 1024 * 1024);
        return new JdbcSlotStorage(this.dpJdbc, this.dpTx, quota, liveness(),
                new ClientRepository(this.cpJdbc)::cidId);
    }

    /// 在控制面注册一个 cid（与 `ClientService.create` 落库形态一致），返回 cid_id。
    public String createCid(String userId, String cid) {
        String cidId = UUID.randomUUID().toString();
        this.cpJdbc.update(
                "INSERT INTO client_namespace (user_id, cid, cid_id, policy_json, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NOW(6), NOW(6))",
                userId, cid, cidId, "{\"v\":1}");
        return cidId;
    }

    public void deleteCid(String userId, String cid) {
        this.cpJdbc.update("DELETE FROM client_namespace WHERE user_id = ? AND cid = ?", userId, cid);
    }

    public String cidId(String userId, String cid) {
        List<String> rows = this.cpJdbc.queryForList(
                "SELECT cid_id FROM client_namespace WHERE user_id = ? AND cid = ?", String.class, userId, cid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long count(String table) {
        Long count = this.dpJdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return count == null ? 0 : count;
    }

    public List<Map<String, Object>> rows(String sql, Object... args) {
        return this.dpJdbc.queryForList(sql, args);
    }

    /// 清空数据行（不重建 schema），让同一测试类里的用例互不影响。
    public void clean() {
        this.dpJdbc.update("DELETE FROM metadata_archive_outbox");
        this.dpJdbc.update("DELETE FROM slot_heat");
        this.dpJdbc.update("DELETE FROM slot_version");
        this.dpJdbc.update("DELETE FROM slot");
        this.dpJdbc.update("DELETE FROM slot_incarnation");
        this.dpJdbc.update("DELETE FROM cid_liveness");
        this.dpJdbc.update("DELETE FROM retention_scan_state");
        this.cpJdbc.update("DELETE FROM client_namespace");
    }

    @Override
    public void close() {
        this.cpDataSource.close();
        this.dpDataSource.close();
        try {
            JdbcTemplate adminJdbc = new JdbcTemplate(this.admin);
            adminJdbc.execute("DROP DATABASE IF EXISTS `" + this.cpSchema + "`");
            adminJdbc.execute("DROP DATABASE IF EXISTS `" + this.dpSchema + "`");
        } finally {
            this.admin.close();
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return value;
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }
}
