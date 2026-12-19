package top.bcw2.slotsync.storage;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/// 数据面缓存 beans。连接按需建立：Redis 未启动不影响应用启动，缓存访问降级为 MySQL。
@Configuration
public class SlotCacheConfig {

    @Bean
    public RedisTemplate<String, byte[]> byteRedisTemplate(
            @Qualifier("dpRedisConnectionFactory") RedisConnectionFactory redisConnectionFactory) {
        RedisTemplate<String, byte[]> template = new RedisTemplate<>();
        template.setConnectionFactory(redisConnectionFactory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(RedisSerializer.byteArray());
        template.afterPropertiesSet();
        return template;
    }

    @Bean
    public SlotCache slotCache(RedisTemplate<String, byte[]> byteRedisTemplate) {
        return new RedisSlotCache(byteRedisTemplate);
    }
}
