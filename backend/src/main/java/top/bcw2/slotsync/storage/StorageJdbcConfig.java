package top.bcw2.slotsync.storage;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.oauth.QuotaProperties;

/// 数据面 JDBC 组件（dp 库专用）。
///
/// Boot 的 JdbcTemplate / TransactionManager 自动配置因存在两个 DataSource
/// （`@ConditionalOnSingleCandidate(DataSource.class)` 不满足）而静默退避，故按流派显式声明，
/// 全部显式绑定 `dpDataSource`，误用不会静默落到 cp 库。
@Configuration
public class StorageJdbcConfig {

    @Bean
    public JdbcTemplate dpJdbcTemplate(@Qualifier("dpDataSource") DataSource dpDataSource) {
        return new JdbcTemplate(dpDataSource);
    }

    @Bean
    public PlatformTransactionManager dpTransactionManager(@Qualifier("dpDataSource") DataSource dpDataSource) {
        return new DataSourceTransactionManager(dpDataSource);
    }

    @Bean
    public TransactionTemplate dpTransactionTemplate(PlatformTransactionManager dpTransactionManager) {
        return new TransactionTemplate(dpTransactionManager);
    }

    @Bean
    public SlotStorage slotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate,
            SlotCache slotCache, QuotaProperties quota) {
        return new CachingSlotStorage(new JdbcSlotStorage(dpJdbcTemplate, dpTransactionTemplate, quota), slotCache);
    }
}
