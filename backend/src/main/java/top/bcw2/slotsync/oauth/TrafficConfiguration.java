package top.bcw2.slotsync.oauth;

import tools.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// 限流与配额 filter 的 bean 定义。
///
/// 这些 filter **必须挂在安全链内部**（`SecurityConfig` 用 `addFilterAfter(..., AuthorizationFilter.class)`
/// 装配），不能注册成外层 servlet filter：Spring Security 的 `FilterChainProxy` 一旦返回就会
/// 清空 `SecurityContextHolder`，order 更靠后的 servlet filter 只能看到匿名身份——user 维度限流
/// 与「已用量 + 本次 body」的配额判定都会静默失效。放在 `AuthorizationFilter` 之后意味着：
/// 未认证请求先 401、scope 不足先 403，只有真正放行的请求才消耗用户预算。
@Configuration(proxyBeanMethods = false)
public class TrafficConfiguration {

    /// 数据面 `/dp/**` 的 user 级预算（`slotsync.rate-limit.*`）。
    @Bean
    RateLimitFilter rateLimitFilter(RateLimitProperties properties, ObjectMapper objectMapper) {
        return new RateLimitFilter(properties, objectMapper);
    }

    /// 控制面 `/cp/**` 独立的 user 级预算（`slotsync.cp.rate-limit.*`），桶表与数据面互不相干。
    @Bean
    RateLimitFilter cpRateLimitFilter(CpRateLimitProperties properties, ObjectMapper objectMapper) {
        return new RateLimitFilter(properties.getCapacity(), properties.getRefillPeriod(), objectMapper, "/cp/");
    }

    @Bean
    QuotaFilter quotaFilter(QuotaProperties properties, UserByteUsage userByteUsage, ObjectMapper objectMapper,
            QuotaLimits quotaLimits, top.bcw2.slotsync.dp.SharingAccessService sharingAccess) {
        return new QuotaFilter(properties, userByteUsage, objectMapper, quotaLimits, sharingAccess);
    }
}
