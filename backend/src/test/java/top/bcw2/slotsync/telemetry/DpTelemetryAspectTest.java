package top.bcw2.slotsync.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.bcw2.slotsync.dp.ChangeStreamService;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.VersionRef;

class DpTelemetryAspectTest {

    private final MeterRegistry registry = new SimpleMeterRegistry();

    private SlotStorage proxiedStorage(SlotStorage target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(new DpTelemetryAspect(registry));
        return factory.getProxy();
    }

    @Test
    void listRecordsDurationAndSlotCount() {
        SlotStorage storage = mock(SlotStorage.class);
        when(storage.list(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new SlotPage(List.of(), 137));

        proxiedStorage(storage).list("u", "cid", 0, 50);

        assertThat(registry.get("slotsync.dp.list.duration").timer().count()).isEqualTo(1);
        assertThat(registry.get("slotsync.dp.list.duration").tag("outcome", "success").timer().count()).isEqualTo(1);
        var slots = registry.get("slotsync.dp.list.slots").summary();
        assertThat(slots.count()).isEqualTo(1);
        assertThat(slots.totalAmount()).isEqualTo(137);
    }

    @Test
    void writeRecordsLatencyAndBytes() {
        SlotStorage storage = mock(SlotStorage.class);
        when(storage.put(anyString(), anyString(), anyString(), any(byte[].class), any()))
                .thenReturn(new VersionRef(1, 1));

        proxiedStorage(storage).put("u", "cid", "sid", new byte[2048], null);

        assertThat(registry.get("slotsync.dp.write.duration").timer().count()).isEqualTo(1);
        var bytes = registry.get("slotsync.dp.write.bytes").summary();
        assertThat(bytes.count()).isEqualTo(1);
        assertThat(bytes.totalAmount()).isEqualTo(2048);
    }

    @Test
    void failedWriteIsTaggedAsError() {
        SlotStorage storage = mock(SlotStorage.class);
        when(storage.put(anyString(), anyString(), anyString(), any(byte[].class), any()))
                .thenThrow(new IllegalStateException("db down"));

        SlotStorage proxy = proxiedStorage(storage);
        try {
            proxy.put("u", "cid", "sid", new byte[4], null);
        } catch (IllegalStateException expected) {
            // 探针不改变业务异常。
        }

        assertThat(registry.get("slotsync.dp.write.duration").tag("outcome", "error").timer().count()).isEqualTo(1);
        assertThat(registry.get("slotsync.dp.write.duration").timer().count()).isEqualTo(1);
    }

    @Test
    void subscribeCountsConnectionsAndTracksActive() {
        ChangeStreamService streams = mock(ChangeStreamService.class);
        // complete() 只标记完成，回调由 MVC 容器触发；裸测试里没有容器，
        // 用子类把注册进来的完成回调截下来手动触发，验证连接释放与幂等。
        class TestEmitter extends SseEmitter {
            final java.util.List<Runnable> completions = new java.util.ArrayList<>();

            @Override
            public synchronized void onCompletion(Runnable callback) {
                super.onCompletion(callback);
                this.completions.add(callback);
            }
        }
        TestEmitter emitter = new TestEmitter();
        when(streams.subscribe(anyString(), anyString())).thenReturn(emitter);

        AspectJProxyFactory factory = new AspectJProxyFactory(streams);
        // ChangeStreamService 实现了 MessageListener，默认会走 JDK 接口代理；
        // 测试要调它自己的 subscribe()，强制类代理（Boot 默认同样是 CGLIB）。
        factory.setProxyTargetClass(true);
        factory.addAspect(new DpTelemetryAspect(registry));
        ChangeStreamService proxy = factory.getProxy();

        proxy.subscribe("u", "cid");

        assertThat(registry.get("slotsync.dp.changestream.connect.total").counter().count()).isEqualTo(1);
        assertThat(registry.get("slotsync.dp.changestream.active").gauge().value()).isEqualTo(1);

        emitter.completions.forEach(Runnable::run);
        assertThat(registry.get("slotsync.dp.changestream.active").gauge().value()).isZero();
        emitter.completions.forEach(Runnable::run);
        assertThat(registry.get("slotsync.dp.changestream.active").gauge().value()).isZero();
    }
}
