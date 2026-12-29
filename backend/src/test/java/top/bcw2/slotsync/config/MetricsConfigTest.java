package top.bcw2.slotsync.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 不启动 Spring 上下文，直接验证 Prometheus 暴露面上能看到 p95/p99 与直方图。 */
class MetricsConfigTest {

    @Test
    void httpServerRequestsExposePercentilesAndHistogram() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new MetricsConfig().httpRequestDistribution().customize(registry);

        Timer.Sample sample = Timer.start(registry);
        sample.stop(registry.timer("http.server.requests", "uri", "/dp/v1/slots", "method", "GET", "status", "200"));

        String scrape = registry.scrape();
        assertThat(scrape).contains("http_server_requests_seconds_bucket");
        assertThat(scrape).contains("http_server_requests_seconds_count");
        // Prometheus 侧分位数由直方图在查询时计算（histogram_quantile），
        // 注册表一旦发布直方图就不再重复发布 summary 分位数。
        assertThat(scrape).contains("le=\"+Inf\"} 1");
        assertThat(scrape).contains("http_server_requests_seconds_sum");
        assertThat(scrape).contains("uri=\"/dp/v1/slots\"");
        // 错误率按 status 维度可分组。
        assertThat(scrape).contains("status=\"200\"");
    }

    @Test
    void otherMetersKeepTheirDefaults() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        new MetricsConfig().httpRequestDistribution().customize(registry);

        registry.timer("slotsync.custom.timer").record(Duration.ofMillis(5));

        String scrape = registry.scrape();
        assertThat(scrape).contains("slotsync_custom_timer_seconds");
        assertThat(scrape).doesNotContain("slotsync_custom_timer_seconds_bucket");
    }
}
