package top.bcw2.slotsync.config;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 网关基线性能指标的分布配置（#27）。
 *
 * <p>请求速率与错误率由 {@code http.server.requests} 的计数自然给出（按 {@code status}、
 * {@code method}、{@code uri} 维度），但延迟需要分位数而不是均值：均值恰好掩盖了用户能感知
 * 到的长尾。这里统一为该计时器打开 p50/p95/p99 与 Prometheus 直方图桶，Grafana 侧用
 * {@code histogram_quantile} 聚合多实例；进程/JVM/连接池等资源指标由 Boot 的
 * {@code MeterBinder} 自动装配，无需在此重复声明。
 */
@Configuration
public class MetricsConfig {

    @Bean
    MeterRegistryCustomizer<MeterRegistry> httpRequestDistribution() {
        return registry -> registry.config().meterFilter(new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                if (!"http.server.requests".equals(id.getName())) {
                    return config;
                }
                return DistributionStatisticConfig.builder()
                        .percentiles(0.5, 0.95, 0.99)
                        .percentilesHistogram(true)
                        .build()
                        .merge(config);
            }
        });
    }
}
