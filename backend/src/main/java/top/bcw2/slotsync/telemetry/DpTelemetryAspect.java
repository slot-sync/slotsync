package top.bcw2.slotsync.telemetry;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.bcw2.slotsync.storage.SlotPage;

/**
 * 数据面遥测探针（#19）。只采集序列，不做任何「要不要建功能」的判断。
 *
 * <p>用切面而不是改动控制器/存储的构造签名：探针是横切关注点，插在
 * {@code SlotStorage} 接口与 {@code ChangeStreamService#subscribe} 上即可覆盖所有
 * 调用方（含 WebUI 与 SDK），业务代码零改动、可整体摘除。
 *
 * <p>数据点与「它支撑的决定」的对应关系见 {@code docs/deployment/telemetry.md}。
 * 所有指标都是低基数的：不带 user/cid/sid 标签，容量倾斜靠分布而不是标签表达。
 */
@Aspect
@Component
public class DpTelemetryAspect {

    private final MeterRegistry registry;
    private final AtomicInteger activeStreams = new AtomicInteger();

    public DpTelemetryAspect(MeterRegistry registry) {
        this.registry = registry;
        // 当前挂着的 SSE 连接数：多实例部署时是每实例值，Grafana 按 instance 展示或求和。
        registry.gauge("slotsync.dp.changestream.active", activeStreams);
    }

    private Timer.Builder timer(String name) {
        return Timer.builder(name).publishPercentiles(0.5, 0.95, 0.99).publishPercentileHistogram();
    }

    /** since 游标决策输入 ①②：一次元数据对账的耗时与 slot 数 N。 */
    @Around("execution(* top.bcw2.slotsync.storage.SlotStorage+.list(..))")
    public Object list(ProceedingJoinPoint pjp) throws Throwable {
        long start = System.nanoTime();
        String outcome = "success";
        try {
            Object result = pjp.proceed();
            if (result instanceof SlotPage page) {
                // N = 该 cid 的 slot 总数（对账成本 O(N) 的规模因子），不是本页条数。
                DistributionSummary.builder("slotsync.dp.list.slots")
                        .description("Slot count per cid observed at metadata list time")
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry)
                        .record(page.total());
            }
            return result;
        } catch (Throwable t) {
            outcome = "error";
            throw t;
        } finally {
            timer("slotsync.dp.list.duration")
                    .description("Wall clock of one metadata list query")
                    .tag("outcome", outcome)
                    .register(registry)
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    /** write-behind 决策输入①②：写 QPS、写延迟分布、写入字节分布。 */
    @Around("execution(* top.bcw2.slotsync.storage.SlotStorage+.put(..))")
    public Object put(ProceedingJoinPoint pjp) throws Throwable {
        long start = System.nanoTime();
        String outcome = "success";
        try {
            Object result = pjp.proceed();
            Object[] args = pjp.getArgs();
            // 签名 (user, cid, sid, byte[] content[, precondition])：字节在索引 3。
            if (args.length > 3 && args[3] instanceof byte[] content) {
                DistributionSummary.builder("slotsync.dp.write.bytes")
                        .description("Value bytes per write")
                        .baseUnit("bytes")
                        .publishPercentiles(0.5, 0.95, 0.99)
                        .register(registry)
                        .record(content.length);
            }
            return result;
        } catch (Throwable t) {
            outcome = "error";
            throw t;
        } finally {
            // 写 QPS 由该计时器的 count/rate 给出；p50/p95/p99 看尾不看均值。
            timer("slotsync.dp.write.duration")
                    .description("Wall clock of one data-plane write (MySQL + Redis)")
                    .tag("outcome", outcome)
                    .register(registry)
                    .record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        }
    }

    /** since 游标决策输入③：变更流连接建立频率（重连 = 新连接）与并发连接数。 */
    @Around("execution(* top.bcw2.slotsync.dp.ChangeStreamService+.subscribe(..))")
    public Object subscribe(ProceedingJoinPoint pjp) throws Throwable {
        Object result = pjp.proceed();
        Counter.builder("slotsync.dp.changestream.connect.total")
                .description("SSE change-stream subscriptions opened (initial + reconnect)")
                .register(registry)
                .increment();
        activeStreams.incrementAndGet();
        if (result instanceof SseEmitter emitter) {
            // completion/timeout/error 可能先后触发，连接只释放一次。
            AtomicBoolean released = new AtomicBoolean();
            Runnable release = () -> {
                if (released.compareAndSet(false, true)) {
                    activeStreams.decrementAndGet();
                }
            };
            emitter.onCompletion(release);
            emitter.onTimeout(release);
            emitter.onError(throwable -> release.run());
        }
        return result;
    }
}
