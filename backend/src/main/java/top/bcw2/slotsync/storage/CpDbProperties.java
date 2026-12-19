package top.bcw2.slotsync.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.cp.db.*`：控制面 MySQL 连接参数（与 `scripts/dev-up.sh` 建的库/账号默认一致）。
@ConfigurationProperties(prefix = "slotsync.cp.db")
public class CpDbProperties {

    /// 控制面库 JDBC 连接串。
    private String jdbcUrl = "jdbc:mysql://127.0.0.1:3306/slotsync_cp";

    /// 数据库用户名。
    private String username = "slotsync";

    /// 数据库密码。
    private String password = "slotsync-dev";

    public String getJdbcUrl() {
        return jdbcUrl;
    }

    public void setJdbcUrl(String jdbcUrl) {
        this.jdbcUrl = jdbcUrl;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }
}
