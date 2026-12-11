package top.bcw2.slotsync.dp;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/// 变更流订阅装配：一个容器订阅单个变更频道，消息交给 [ChangeStreamService] 扇出到 SSE 连接。
@Configuration
public class ChangeStreamConfig {

    @Bean
    public RedisMessageListenerContainer changeStreamContainer(RedisConnectionFactory connectionFactory,
            ChangeStreamService changeStreamService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(changeStreamService, new ChannelTopic(ChangeEventPublisher.CHANNEL));
        return container;
    }
}
