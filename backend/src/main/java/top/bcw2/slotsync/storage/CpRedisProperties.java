package top.bcw2.slotsync.storage;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.cp.redis.*`：控制面 Redis（默认值来自 `scripts/dev-up.sh`）
@ConfigurationProperties(prefix = "slotsync.cp.redis")
public class CpRedisProperties {

    /// Redis 主机。
    private String host = "127.0.0.1";

    /// Redis 端口。
    private int port = 6379;

    /// 命令超时。
    private Duration timeout = Duration.ofSeconds(2);

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }
}
