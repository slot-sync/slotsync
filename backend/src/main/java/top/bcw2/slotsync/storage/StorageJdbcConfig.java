package top.bcw2.slotsync.storage;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.oauth.QuotaLimits;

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

    /// liveness / incarnation 的 SQL 收口，写路径与 GC 共用。
    @Bean
    public LivenessStore livenessStore(@Qualifier("dpJdbcTemplate") JdbcTemplate dpJdbcTemplate) {
        return new LivenessStore(dpJdbcTemplate);
    }

    /// 写路径的控制面身份查询（issue #12）：每次写都重新问 `client_namespace`。
    @Bean
    public CidIdentitySource cidIdentitySource(ClientRepository clientRepository) {
        return clientRepository::cidId;
    }

    @Bean
    public SlotStorage slotStorage(JdbcTemplate dpJdbcTemplate, TransactionTemplate dpTransactionTemplate,
            SlotCache slotCache, QuotaProperties quota, LivenessStore livenessStore,
            CidIdentitySource cidIdentitySource, QuotaLimits quotaLimits) {
        return new CachingSlotStorage(
                new JdbcSlotStorage(dpJdbcTemplate, dpTransactionTemplate, quota, livenessStore, cidIdentitySource,
                        quotaLimits),
                slotCache);
    }
}
