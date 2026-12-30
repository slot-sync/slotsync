package top.bcw2.slotsync.dp;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import tools.jackson.databind.ObjectMapper;

/// 变更流：维护活跃 SSE 连接，消费 Redis pub/sub 的变更事件，按 sid 合并后推送。
///
/// - 首帧 `ready`；`change`（upsert/delete）；`fatal{cid_deleted}`；心跳 `: ping`（注释帧）。
/// - 按 `sid` 合并：50ms 窗口内同一 sid 只推最后一个版本。
/// - 心跳周期内检查 cid 是否仍存活，已删 → `fatal` 并关闭（cp 删除后 dp 侧感知）。
/// - 推送失败/超时/完成都从注册表移除；不保证送达，客户端重连做列表对账。
///
/// 帧发送收口在 [FrameSink]：生产实现包一层 [SseEmitter]，测试用记录型 sink，因此合流逻辑
/// 不必依赖 Servlet 容器。
@Service
public class ChangeStreamService implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(ChangeStreamService.class);

    /// 合并窗口（ms）。
    private static final long COALESCE_MS = 50;

    /// 心跳周期（s）。
    private static final long HEARTBEAT_SECONDS = 15;

    /// 一帧的发送目标（生产 = SSE，测试 = 记录器）。
    interface FrameSink {

        void event(String name, String data);

        void ping();

        void complete();

        /// 发送失败（连接已断）。
        boolean failed();
    }

    private final Map<String, Set<Stream>> streams = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, task -> {
        Thread thread = new Thread(task, "change-stream");
        thread.setDaemon(true);
        return thread;
    });
    private final ObjectMapper mapper;
    private final CidChecker cidChecker;

    public ChangeStreamService(ObjectMapper mapper, CidChecker cidChecker) {
        this.mapper = mapper;
        this.cidChecker = cidChecker;
        this.scheduler.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    /// 建立一条订阅：发 `ready` 首帧并登记到 (user, cid) 的连接集合。
    public SseEmitter subscribe(String userId, String cid) {
        return subscribe(userId, cid, sid -> true, () -> true);
    }

    /// Prefix-limited shared subscription. The access check is re-evaluated on
    /// heartbeat so revocation also closes an already-open stream.
    public SseEmitter subscribe(String userId, String cid, java.util.function.Predicate<String> sidFilter,
            java.util.function.BooleanSupplier accessStillValid) {
        SseEmitter emitter = new SseEmitter(0L);
        SseFrameSink sink = new SseFrameSink(emitter);
        Stream stream = addStream(userId, cid, sink, sidFilter, accessStillValid);
        emitter.onCompletion(() -> remove(stream));
        emitter.onTimeout(() -> remove(stream));
        emitter.onError(ex -> remove(stream));
        sink.event("ready", "{}");
        return emitter;
    }

    /// 测试用注册入口：用给定 sink 建立一条订阅（不发 SSE 头）。
    Stream subscribeWithSink(String userId, String cid, FrameSink sink) {
        Stream stream = addStream(userId, cid, sink);
        sink.event("ready", "{}");
        return stream;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            ChangeEvent event = this.mapper.readValue(message.getBody(), ChangeEvent.class);
            Set<Stream> set = this.streams.get(key(event.userId(), event.cid()));
            if (set == null) {
                return;
            }
            for (Stream stream : set) {
                stream.enqueue(event);
            }
        } catch (RuntimeException ex) {
            log.warn("change stream: bad event: {}", ex.toString());
        }
    }

    void heartbeat() {
        for (Set<Stream> set : this.streams.values()) {
            for (Stream stream : set) {
                try {
                    stream.sink.ping();
                    if (stream.sink.failed()) {
                        remove(stream);
                        continue;
                    }
                    if (!this.cidChecker.exists(stream.userId, stream.cid)) {
                        stream.sink.event("fatal", "{\"reason\":\"cid_deleted\"}");
                        stream.sink.complete();
                        remove(stream);
                    } else if (!stream.accessStillValid.getAsBoolean()) {
                        stream.sink.event("fatal", "{\"reason\":\"access_revoked\"}");
                        stream.sink.complete();
                        remove(stream);
                    }
                } catch (RuntimeException ex) {
                    log.warn("change stream: heartbeat failed for {}/{}: {}",
                            stream.userId, stream.cid, ex.toString());
                }
            }
        }
    }

    private Stream addStream(String userId, String cid, FrameSink sink) {
        return addStream(userId, cid, sink, sid -> true, () -> true);
    }

    private Stream addStream(String userId, String cid, FrameSink sink,
            java.util.function.Predicate<String> sidFilter, java.util.function.BooleanSupplier accessStillValid) {
        Stream stream = new Stream(userId, cid, sink, sidFilter, accessStillValid);
        this.streams.compute(key(userId, cid), (k, existing) -> {
            Set<Stream> set = existing != null ? existing : ConcurrentHashMap.newKeySet();
            set.add(stream);
            return set;
        });
        return stream;
    }

    void remove(Stream stream) {
        this.streams.computeIfPresent(key(stream.userId, stream.cid), (k, set) -> {
            set.remove(stream);
            return set.isEmpty() ? null : set;
        });
    }

    private static String key(String userId, String cid) {
        return userId + "\u0000" + cid;
    }

    /// 生产实现：把帧写到 [SseEmitter]，失败置 failed。
    private final class SseFrameSink implements FrameSink {

        private final SseEmitter emitter;
        private volatile boolean failed;

        SseFrameSink(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override
        public void event(String name, String data) {
            try {
                this.emitter.send(SseEmitter.event().name(name).data(data));
            } catch (IOException | IllegalStateException ex) {
                this.failed = true;
            }
        }

        @Override
        public void ping() {
            try {
                this.emitter.send(SseEmitter.event().comment("ping"));
            } catch (IOException | IllegalStateException ex) {
                this.failed = true;
            }
        }

        @Override
        public void complete() {
            try {
                this.emitter.complete();
            } catch (IllegalStateException ex) {
                this.failed = true;
            }
        }

        @Override
        public boolean failed() {
            return this.failed;
        }
    }

    /// 一条订阅：持有 sink 与按 sid 的待发缓冲。
    final class Stream {

        private final String userId;
        private final String cid;
        private final FrameSink sink;
        private final java.util.function.Predicate<String> sidFilter;
        private final java.util.function.BooleanSupplier accessStillValid;
        private final Map<String, ChangeEvent> pending = new HashMap<>();
        private boolean flushScheduled;

        Stream(String userId, String cid, FrameSink sink, java.util.function.Predicate<String> sidFilter,
                java.util.function.BooleanSupplier accessStillValid) {
            this.userId = userId;
            this.cid = cid;
            this.sink = sink;
            this.sidFilter = sidFilter;
            this.accessStillValid = accessStillValid;
        }

        synchronized void enqueue(ChangeEvent event) {
            if (!this.sidFilter.test(event.sid())) return;
            this.pending.put(event.sid(), event); // 同一 sid last-wins
            if (!this.flushScheduled) {
                this.flushScheduled = true;
                scheduler.schedule(this::flush, COALESCE_MS, TimeUnit.MILLISECONDS);
            }
        }

        private synchronized void flush() {
            this.flushScheduled = false;
            Map<String, ChangeEvent> copy = new HashMap<>(this.pending);
            this.pending.clear();
            for (ChangeEvent event : copy.values()) {
                this.sink.event("change", data(event));
                if (this.sink.failed()) {
                    remove(this);
                    return;
                }
            }
        }

        private String data(ChangeEvent event) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("op", event.op());
            payload.put("sid", event.sid());
            if (event.version() != null) {
                payload.put("version", event.version());
                payload.put("incarnation", event.incarnation());
            }
            return mapper.writeValueAsString(payload);
        }
    }
}
