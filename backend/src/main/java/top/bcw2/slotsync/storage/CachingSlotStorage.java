package top.bcw2.slotsync.storage;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/// 全量双写 + 读回填（p1 形态）：
///
/// - 写：MySQL 落库（事务）后先逐出再写 Redis，保证无陈旧命中；
/// - 读：Redis 命中直接返回，未命中回源 MySQL 并回填；
/// - 删：MySQL 删除后逐出缓存；
/// - 列表/历史不缓存（p1 不引入列表缓存一致性面）；GC 操作直通 MySQL。
public class CachingSlotStorage implements AttributedSlotStorage {

    private final SlotStorage delegate;
    private final SlotCache cache;

    public CachingSlotStorage(SlotStorage delegate, SlotCache cache) {
        this.delegate = delegate;
        this.cache = cache;
    }

    @Override
    public VersionRef put(String userId, String cid, String sid, byte[] content, WritePrecondition precondition) {
        return putInternal(userId, cid, sid, content, precondition, userId);
    }

    @Override
    public VersionRef put(String userId, String cid, String sid, byte[] content, WritePrecondition precondition,
            String actorId) {
        return putInternal(userId, cid, sid, content, precondition, actorId);
    }

    private VersionRef putInternal(String userId, String cid, String sid, byte[] content,
            WritePrecondition precondition, String actorId) {
        try {
            VersionRef version = delegate instanceof AttributedSlotStorage attributed
                    ? attributed.put(userId, cid, sid, content, precondition, actorId)
                    : delegate.put(userId, cid, sid, content, precondition);
            cache.evict(userId, cid, sid);
            cache.put(userId, cid, sid, new SlotValue(version, content, actorId));
            return version;
        } catch (PreconditionFailedException ex) {
            // 前提失败说明库里的当前版本和缓存可能不一致；逐出后让重试读到最新值。
            cache.evict(userId, cid, sid);
            throw ex;
        }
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
    public boolean delete(String userId, String cid, String sid, WritePrecondition precondition) {
        try {
            boolean existed = delegate.delete(userId, cid, sid, precondition);
            cache.evict(userId, cid, sid);
            return existed;
        } catch (PreconditionFailedException ex) {
            cache.evict(userId, cid, sid);
            throw ex;
        }
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit) {
        return delegate.list(userId, cid, offset, limit);
    }

    @Override
    public SlotPage list(String userId, String cid, int offset, int limit, java.util.Set<String> sidPrefixes) {
        return delegate.list(userId, cid, offset, limit, sidPrefixes);
    }

    @Override
    public VersionPage listVersions(String userId, String cid, String sid, int offset, int limit) {
        return delegate.listVersions(userId, cid, sid, offset, limit);
    }

    @Override
    public VersionContent getVersion(String userId, String cid, String sid, long version) {
        return delegate.getVersion(userId, cid, sid, version);
    }

    @Override
    public List<VersionRow> listVersionRows(String userId, String cid, String sid) {
        return delegate.listVersionRows(userId, cid, sid);
    }

    @Override
    public List<String> listSlotIds(String userId, String cid) {
        return delegate.listSlotIds(userId, cid);
    }

    @Override
    public List<String> listCids(String userId) {
        return delegate.listCids(userId);
    }

    /// 聚合值不缓存：直接回源 MySQL 算，避免缓存与库内实际字节漂移。
    @Override
    public long totalBytes(String userId, String cid) {
        return delegate.totalBytes(userId, cid);
    }

    @Override
    public long totalBytes(String userId) {
        return delegate.totalBytes(userId);
    }

    /// 聚合查询不缓存：直接回源 MySQL，避免缓存与库内实际活动次数漂移。
    @Override
    public List<HeatmapDay> heatmap(String userId, String cid, LocalDate start, LocalDate end) {
        return delegate.heatmap(userId, cid, start, end);
    }

    @Override
    public void markCheckpoints(List<Long> versionIds) {
        delegate.markCheckpoints(versionIds);
    }

    @Override
    public void reclaimContents(List<Long> versionIds) {
        delegate.reclaimContents(versionIds);
    }

    @Override
    public Optional<StoredVersion> storedVersion(String userId, String cid, String sid, long version) {
        return delegate.storedVersion(userId, cid, sid, version);
    }

    @Override
    public List<Long> patches(String userId, String cid, String sid, long baseVersion) {
        return delegate.patches(userId, cid, sid, baseVersion);
    }

    /// 物化不改值（还原后字节一致），无需逐出缓存。
    @Override
    public void materialize(String userId, String cid, String sid, long version) {
        delegate.materialize(userId, cid, sid, version);
    }

    /// 删版本可能删掉当前版本，逐出缓存。
    @Override
    public void deleteVersion(String userId, String cid, String sid, long version) {
        delegate.deleteVersion(userId, cid, sid, version);
        cache.evict(userId, cid, sid);
    }

    @Override
    public Optional<Long> latestCheckpoint(String userId, String cid, String sid) {
        return delegate.latestCheckpoint(userId, cid, sid);
    }
}
