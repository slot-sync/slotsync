package top.bcw2.slotsync.policy;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.storage.SlotStorage;

/// 保留引擎/策略解析的装配。
@Configuration
public class RetentionConfig {

    @Bean
    public PolicySpecV1 policySpecV1(ObjectMapper objectMapper) {
        return new PolicySpecV1(objectMapper);
    }

    @Bean
    public RetentionEngine retentionEngine(SlotStorage slotStorage) {
        return new RetentionEngine(slotStorage);
    }
}
