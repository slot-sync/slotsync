package top.bcw2.slotsync.storage;

/// 全量双写 + 读回填（p1 形态）：
///
/// - 写：MySQL 落库（事务）后先逐出再写 Redis，保证无陈旧命中；
/// - 读：Redis 命中直接返回，未命中回源 MySQL 并回填；
/// - 删：MySQL 删除后逐出缓存；
/// - 列表不缓存（列表对账走 MySQL，p1 不引入列表缓存一致性面）。
public class CachingSlotStorage implements SlotStorage {

    private final SlotStorage delegate;
    private final SlotCache cache;

    public CachingSlotStorage(SlotStorage delegate, SlotCache cache) {
        this.delegate = delegate;
        this.cache = cache;
    }

    @Override
    public long put(String userId, String cid, String sid, byte[] content) {
        long version = delegate.put(userId, cid, sid, content);
        cache.evict(userId, cid, sid);
        cache.put(userId, cid, sid, new SlotValue(version, content));
        return version;
    }

    @Override
    public SlotValue get(String userId, String cid, String sid) {
        SlotValue cached = cache.get(userId, cid, sid);
        if (cached != null) {
            return cached;
        }
        SlotValue value = delegate.get(userId, cid, sid);
        if (value != null) {
            cache.put(userId, cid, sid, value);
        }
        return value;
    }

    @Override
    public boolean delete(String userId, String cid, String sid) {
        boolean existed = delegate.delete(userId, cid, sid);
        cache.evict(userId, cid, sid);
        return existed;
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit) {
        return delegate.list(userId, cid, offset, limit);
    }
}
