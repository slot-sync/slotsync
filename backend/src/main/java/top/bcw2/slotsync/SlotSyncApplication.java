package top.bcw2.slotsync;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
// 调度：删除墓碑的 GC 按固定周期跑（见 `gc.TombstoneGc`）。
@EnableScheduling
public class SlotSyncApplication {

    public static void main(String[] args) {
        SpringApplication.run(SlotSyncApplication.class, args);
    }
}
