package top.bcw2.slotsync.storage;

/// 数据面 slot 缓存（Redis，可重建）。
///
/// 约定：缓存失败必须降级到 MySQL，不影响正确性（「Redis 全部键均为可重建缓存，丢失不丢数据」）。
public interface SlotCache {

    /// 取缓存；未命中/异常返回 null。
    SlotValue get(String userId, String cid, String sid);

    /// 写入缓存；异常忽略。
    void put(String userId, String cid, String sid, SlotValue value);

    /// 淘汰缓存；异常忽略。
    void evict(String userId, String cid, String sid);
}
