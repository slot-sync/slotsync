package top.bcw2.slotsync.dp;

import java.io.IOException;
import java.util.HashMap;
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
@Service
public class ChangeStreamService implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(ChangeStreamService.class);

    /// 合并窗口（ms）。
    private static final long COALESCE_MS = 50;

    /// 心跳周期（s）。
    private static final long HEARTBEAT_SECONDS = 15;

    private final Map<String, Set<Stream>> streams = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final ObjectMapper mapper;
    private final CidChecker cidChecker;

    public ChangeStreamService(ObjectMapper mapper, CidChecker cidChecker) {
        this.mapper = mapper;
        this.cidChecker = cidChecker;
        this.scheduler.scheduleAtFixedRate(this::heartbeat, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    /// 建立一条订阅：发 `ready` 首帧并登记到 (user, cid) 的连接集合。
    public SseEmitter subscribe(String userId, String cid) {
        SseEmitter emitter = new SseEmitter(0L);
        Stream stream = new Stream(userId, cid, emitter);
        this.streams.computeIfAbsent(key(userId, cid), k -> ConcurrentHashMap.newKeySet()).add(stream);
        emitter.onCompletion(() -> remove(stream));
        emitter.onTimeout(() -> remove(stream));
        emitter.onError(ex -> remove(stream));
        send(stream, "ready", "{}");
        return emitter;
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

    private void heartbeat() {
        for (Set<Stream> set : this.streams.values()) {
            for (Stream stream : set) {
                try {
                    stream.emitter.send(SseEmitter.event().comment("ping"));
                } catch (IOException | IllegalStateException ex) {
                    remove(stream);
                    continue;
                }
                if (!this.cidChecker.exists(stream.userId, stream.cid)) {
                    send(stream, "fatal", "{\"reason\":\"cid_deleted\"}");
                    stream.emitter.complete();
                    remove(stream);
                }
            }
        }
    }

    private void send(Stream stream, String name, String data) {
        try {
            stream.emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException | IllegalStateException ex) {
            remove(stream);
        }
    }

    private void remove(Stream stream) {
        Set<Stream> set = this.streams.get(key(stream.userId, stream.cid));
        if (set != null) {
            set.remove(stream);
            if (set.isEmpty()) {
                this.streams.remove(key(stream.userId, stream.cid));
            }
        }
    }

    private static String key(String userId, String cid) {
        return userId + "\u0000" + cid;
    }

    /// 一条订阅：持有 emitter 与按 sid 的待发缓冲。
    private final class Stream {

        private final String userId;
        private final String cid;
        private final SseEmitter emitter;
        private final Map<String, ChangeEvent> pending = new HashMap<>();
        private boolean flushScheduled;

        Stream(String userId, String cid, SseEmitter emitter) {
            this.userId = userId;
            this.cid = cid;
            this.emitter = emitter;
        }

        synchronized void enqueue(ChangeEvent event) {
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
                send(Stream.this, "change", data(event));
            }
        }

        private String data(ChangeEvent event) {
            if (event.version() == null) {
                return "{\"op\":\"" + event.op() + "\",\"sid\":\"" + event.sid() + "\"}";
            }
            return "{\"op\":\"" + event.op() + "\",\"sid\":\"" + event.sid() + "\",\"version\":"
                    + event.version() + "}";
        }
    }
}
