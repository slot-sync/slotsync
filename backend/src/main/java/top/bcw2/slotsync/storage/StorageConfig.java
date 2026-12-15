package top.bcw2.slotsync.storage;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// 双 DataSource + 双 Flyway
///
/// 连接参数来自 `slotsync.dp.db.*` / `slotsync.cp.db.*`（见 [DpDbProperties]、[CpDbProperties]）。
///
/// 三个必须显式处理的点（2a 实证项）：
///
/// - 两个 DataSource 是对等 bean，不设 `@Primary`：dp 与 cp 无主次之分，
///   任何注入点一律按 bean 名 `@Qualifier` 显式取，误用不会静默落到另一个库。
///   副作用是 Boot 那些 `@ConditionalOnSingleCandidate(DataSource.class)` 的自动配置
///   （JdbcTemplate、DataSourceTransactionManager）会静默退避——这是预期的：
///   本项目不依赖自动装配的 JdbcTemplate/事务管理器，需要时按流派各自显式声明。
/// - Boot 的 Flyway 自动配置在容器已有 `Flyway` bean 时退避
///   （FlywayAutoConfiguration.FlywayConfiguration 标注 `@ConditionalOnMissingBean(Flyway.class)`），
///   因此两套迁移都必须自己声明并 `initMethod = "migrate"`，不会与自动配置叠加。
/// - 两套 history 表名显式分开（flyway_schema_history_dp/cp）。两 schema 物理隔离本已
///   不互相污染，显式表名让「两套历史」在同一 schema 误配时也能立刻暴露而非静默合流。
///
/// 任何端点只写一个库；跨边界的删除靠数据面 liveness GC 异步回收，不使用跨 schema 事务（§4.1 D3）。
@Configuration
@EnableConfigurationProperties({DpDbProperties.class, CpDbProperties.class})
public class StorageConfig {

    @Bean
    public DataSource dpDataSource(DpDbProperties properties) {
        return hikari(properties, "slotsync-dp");
    }

    @Bean
    public DataSource cpDataSource(CpDbProperties properties) {
        return hikari(properties, "slotsync-cp");
    }

    private static HikariDataSource hikari(DpDbProperties properties, String poolName) {
        return hikari(properties.getJdbcUrl(), properties.getUsername(), properties.getPassword(), poolName);
    }

    private static HikariDataSource hikari(CpDbProperties properties, String poolName) {
        return hikari(properties.getJdbcUrl(), properties.getUsername(), properties.getPassword(), poolName);
    }

    private static HikariDataSource hikari(String jdbcUrl, String username, String password, String poolName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(jdbcUrl);
        ds.setUsername(username);
        ds.setPassword(password);
        ds.setPoolName(poolName);
        return ds;
    }

    @Bean(initMethod = "migrate")
    public Flyway dpFlyway(@Qualifier("dpDataSource") DataSource dpDataSource) {
        return Flyway.configure()
                .dataSource(dpDataSource)
                .locations("classpath:db/migration/dp")
                .table("flyway_schema_history_dp")
                .load();
    }

    @Bean(initMethod = "migrate")
    public Flyway cpFlyway(@Qualifier("cpDataSource") DataSource cpDataSource) {
        return Flyway.configure()
                .dataSource(cpDataSource)
                .locations("classpath:db/migration/cp")
                .table("flyway_schema_history_cp")
                .load();
    }
}