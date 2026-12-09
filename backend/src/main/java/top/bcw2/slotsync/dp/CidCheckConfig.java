package top.bcw2.slotsync.dp;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/// cid 校验装配：接控制面的真实实现（查 `client_namespace`）。
///
/// 换成 mock 会让「cid 已删除但写入还在路上」的数据落进已删除的命名空间（orphan），
/// 所以生产装配只给真实实现；测试用替身自己 new。
@Configuration
public class CidCheckConfig {

    @Bean
    public CidChecker cidChecker(@Qualifier("cpJdbcTemplate") JdbcTemplate cpJdbcTemplate) {
        return new NamespaceCidChecker(cpJdbcTemplate);
    }
}
