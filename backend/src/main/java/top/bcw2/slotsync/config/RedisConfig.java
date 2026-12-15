package top.bcw2.slotsync.config;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import top.bcw2.slotsync.storage.CpRedisProperties;
import top.bcw2.slotsync.storage.DpRedisProperties;

@Configuration
@EnableConfigurationProperties({DpRedisProperties.class, CpRedisProperties.class})
public class RedisConfig {

    @Bean
    @Primary
    public LettuceConnectionFactory dpRedisConnectionFactory(DpRedisProperties properties) {
        return connectionFactory(properties.getHost(), properties.getPort(), properties.getTimeout());
    }

    @Bean
    public LettuceConnectionFactory cpRedisConnectionFactory(CpRedisProperties properties) {
        return connectionFactory(properties.getHost(), properties.getPort(), properties.getTimeout());
    }

    private static LettuceConnectionFactory connectionFactory(String host, int port, Duration timeout) {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(host, port);
        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(timeout)
                .build();
        return new LettuceConnectionFactory(standalone, client);
    }
}
