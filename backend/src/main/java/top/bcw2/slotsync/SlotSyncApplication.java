package top.bcw2.slotsync;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

// dp/cp 两套 connection factory 是对等 bean（见 `config.RedisConfig`），刻意不设 @Primary，
// 未加 @Qualifier 的注入应当在启动期直接炸掉。代价是 Boot 的 Redis 自动配置（默认
// template / reactive template / repositories）都假设唯一候选，会先在启动期失败；这些
// 自动配置本项目一概不用，template 由 `storage.SlotCacheConfig`、`dp.ChangeStreamConfig`
// 自己声明，故整体排除（health 的 Composite contributor 支持多 factory，无需排除）。
@SpringBootApplication(exclude = {
        DataRedisAutoConfiguration.class,
        DataRedisReactiveAutoConfiguration.class,
        DataRedisRepositoriesAutoConfiguration.class,
})
// 调度：liveness GC（按 cid_id 问控制面存活）按固定周期跑（见 `gc.LivenessGc`）。
@EnableScheduling
public class SlotSyncApplication {

    public static void main(String[] args) {
        SpringApplication.run(SlotSyncApplication.class, args);
    }
}
