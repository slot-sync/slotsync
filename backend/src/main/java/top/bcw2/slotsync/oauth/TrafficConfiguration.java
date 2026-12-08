package top.bcw2.slotsync.oauth;

import tools.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// 限流与配额 filter 的注册（不属于安全链，注册为 servlet filter）。
///
/// 组合型 order 的取值：Spring Security 默认过滤器链 order=-100，因此
/// 限流 -90、配额 -80 都在安全过滤链之后执行——请求必已登录（匿名请求不会
/// 消耗用户预算），`SecurityContextHolder` 中可取到用户身份。
@Configuration(proxyBeanMethods = false)
public class TrafficConfiguration {

    static final int RATE_LIMIT_ORDER = -90;

    static final int QUOTA_ORDER = -80;

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitProperties properties,
            ObjectMapper objectMapper) {
        FilterRegistrationBean<RateLimitFilter> registration =
                new FilterRegistrationBean<>(new RateLimitFilter(properties, objectMapper));
        registration.setOrder(RATE_LIMIT_ORDER);
        return registration;
    }

    @Bean
    FilterRegistrationBean<QuotaFilter> quotaFilterRegistration(QuotaProperties properties,
            UserByteUsage userByteUsage, ObjectMapper objectMapper) {
        FilterRegistrationBean<QuotaFilter> registration =
                new FilterRegistrationBean<>(new QuotaFilter(properties, userByteUsage, objectMapper));
        registration.setOrder(QUOTA_ORDER);
        // 只挂在数据面写路径上，读请求不经过配额判定。
        registration.addUrlPatterns("/dp/v1/clients/*");
        return registration;
    }

    /// 数据面尚未落地时已用量恒为 0；W1/W2 数据面模块提供真实实现后按 spring 覆盖。
    @Bean
    @ConditionalOnMissingBean(UserByteUsage.class)
    UserByteUsage noOpUserByteUsage() {
        return username -> 0L;
    }
}