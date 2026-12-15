package top.bcw2.slotsync.config;

import java.time.Duration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

import top.bcw2.slotsync.gc.LivenessGc;
import top.bcw2.slotsync.policy.RetentionScheduler;

@Configuration
@EnableConfigurationProperties(GcProperties.class)
public class GcSchedulingConfig implements SchedulingConfigurer {

    private final GcProperties gc;
    private final LivenessGc livenessGc;
    private final RetentionScheduler retentionScheduler;

    public GcSchedulingConfig(GcProperties gc, LivenessGc livenessGc,
            RetentionScheduler retentionScheduler) {
        this.gc = gc;
        this.livenessGc = livenessGc;
        this.retentionScheduler = retentionScheduler;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(new FixedDelayTask(this.livenessGc::scheduledPurge,
                Duration.ofMillis(this.gc.getLivenessIntervalMs()),
                Duration.ofMillis(this.gc.getLivenessInitialDelayMs())));
        registrar.addFixedDelayTask(new FixedDelayTask(this.retentionScheduler::scheduledScan,
                Duration.ofMillis(this.gc.getRetentionIntervalMs()),
                Duration.ofMillis(this.gc.getRetentionInitialDelayMs())));
    }
}
