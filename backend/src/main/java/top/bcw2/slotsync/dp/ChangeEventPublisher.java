package top.bcw2.slotsync.dp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.storage.VersionRef;

/// 变更事件发布：dp 写/删路径把变更发到 Redis pub/sub，由各实例的 SSE 连接扇出。
///
/// 失败只记日志、不影响写路径（变更流不保证送达，客户端重连做列表对账）。
@Service
public class ChangeEventPublisher {

    /// 单频道 + 载荷带 (user, cid)：各实例只需订阅一个频道，避免按连接动态订阅。
    static final String CHANNEL = "slotsync:change-events";

    private static final Logger log = LoggerFactory.getLogger(ChangeEventPublisher.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public ChangeEventPublisher(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    public void upsert(String userId, String cid, String sid, VersionRef version) {
        publish(new ChangeEvent(userId, cid, "upsert", sid, version.version(), version.incarnation()));
    }

    public void delete(String userId, String cid, String sid) {
        publish(new ChangeEvent(userId, cid, "delete", sid, null, null));
    }

    private void publish(ChangeEvent event) {
        try {
            this.redis.convertAndSend(CHANNEL, this.mapper.writeValueAsString(event));
        } catch (RuntimeException ex) {
            log.warn("change event publish failed: {}", ex.toString());
        }
    }
}
