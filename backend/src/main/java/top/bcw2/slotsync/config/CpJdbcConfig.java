package top.bcw2.slotsync.config;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/// 控制面 JDBC 组件（cp 库专用）。
///
/// 与 [top.bcw2.slotsync.storage.StorageJdbcConfig] 对称：Boot 的 JdbcTemplate /
/// TransactionManager 自动配置因两个 DataSource 退避，按流派显式声明；
/// 全部显式绑定 `cpDataSource`，误用不会静默落到 dp 库。
@Configuration
public class CpJdbcConfig {

    @Bean
    public JdbcTemplate cpJdbcTemplate(@Qualifier("cpDataSource") DataSource cpDataSource) {
        return new JdbcTemplate(cpDataSource);
    }

    @Bean
    public PlatformTransactionManager cpTransactionManager(@Qualifier("cpDataSource") DataSource cpDataSource) {
        return new DataSourceTransactionManager(cpDataSource);
    }

    @Bean
    public TransactionTemplate cpTransactionTemplate(
            @Qualifier("cpTransactionManager") PlatformTransactionManager cpTransactionManager) {
        return new TransactionTemplate(cpTransactionManager);
    }
}