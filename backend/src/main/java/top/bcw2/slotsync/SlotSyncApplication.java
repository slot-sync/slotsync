package top.bcw2.slotsync;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

// 数据面/控制面的两套 Redis 连接工厂是对等 bean，不设 @Primary；未按 @Qualifier 区分
// 的 RedisConnectionFactory 注入应在启动时失败。仅排除会因「存在多个候选」而无法装配
// 的两个自动配置；DataRedisAutoConfiguration 的模板 bean 会按单候选条件自行退避，
// DataRedisHealthContributorAutoConfiguration 会聚合全部工厂，不能排除。
@SpringBootApplication(exclude = {
        DataRedisReactiveAutoConfiguration.class,
        DataRedisRepositoriesAutoConfiguration.class
})
// 调度：liveness GC（按 cid_id 问控制面存活）按固定周期跑（见 `gc.LivenessGc`）。
@EnableScheduling
public class SlotSyncApplication {

    public static void main(String[] args) {
        SpringApplication.run(SlotSyncApplication.class, args);
    }
}
