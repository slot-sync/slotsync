package top.bcw2.slotsync.storage;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;

/// Redis 实现：值为 `<version>:<content-bytes>`（二进制安全），key 用 Base64Url 编码规避分隔符冲突。
///
/// 所有 Redis 访问异常一律降级（读 miss / 写忽略），保证 Redis 缺失时系统仍以 MySQL 为准正常工作。
public class RedisSlotCache implements SlotCache {

    private static final Logger log = LoggerFactory.getLogger(RedisSlotCache.class);
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();

    private final RedisTemplate<String, byte[]> redis;

    public RedisSlotCache(RedisTemplate<String, byte[]> redis) {
        this.redis = redis;
    }

    static String key(String userId, String cid, String sid) {
        // v2：值前缀从 `<version>:` 改成 `<incarnation>:<version>|`；旧键不再兼容，
        // 换前缀让升级后不会读到旧格式的缓存条目。
        return "dp:slot:v2:"
                + ENC.encodeToString(userId.getBytes(StandardCharsets.UTF_8)) + ":"
                + ENC.encodeToString(cid.getBytes(StandardCharsets.UTF_8)) + ":"
                + ENC.encodeToString(sid.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public SlotValue get(String userId, String cid, String sid) {
        try {
            byte[] raw = redis.opsForValue().get(key(userId, cid, sid));
            if (raw == null) {
                return null;
            }
            int sep = -1;
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] == '|') {
                    sep = i;
                    break;
                }
            }
            if (sep < 0) {
                return null;
            }
            VersionRef version = VersionRef.parse(new String(raw, 0, sep, StandardCharsets.UTF_8));
            return new SlotValue(version, Arrays.copyOfRange(raw, sep + 1, raw.length));
        } catch (RuntimeException e) {
            log.warn("slot cache get failed, falling back to MySQL: {}", e.toString());
            return null;
        }
    }

    @Override
    public void put(String userId, String cid, String sid, SlotValue value) {
        try {
            byte[] prefix = (value.version().token() + "|").getBytes(StandardCharsets.UTF_8);
            byte[] content = value.content() == null ? new byte[0] : value.content();
            byte[] raw = new byte[prefix.length + content.length];
            System.arraycopy(prefix, 0, raw, 0, prefix.length);
            System.arraycopy(content, 0, raw, prefix.length, content.length);
            redis.opsForValue().set(key(userId, cid, sid), raw);
        } catch (RuntimeException e) {
            log.warn("slot cache put failed: {}", e.toString());
        }
    }

    @Override
    public void evict(String userId, String cid, String sid) {
        try {
            redis.delete(key(userId, cid, sid));
        } catch (RuntimeException e) {
            log.warn("slot cache evict failed: {}", e.toString());
        }
    }
}
