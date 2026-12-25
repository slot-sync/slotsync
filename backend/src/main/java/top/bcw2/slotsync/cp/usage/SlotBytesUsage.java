package top.bcw2.slotsync.cp.usage;

import org.springframework.stereotype.Component;

import top.bcw2.slotsync.oauth.UserByteUsage;
import top.bcw2.slotsync.storage.SlotStorage;

/// 用户已用字节数：数据面**保留内容**的字节合计（派生值，可全量重算）。
///
/// 口径：`slot_version` 里所有未回收版本的 size 之和（含历史版本）——库里真正存着的
/// 字节。历史版本的内容照样占库，只算「每个 slot 的最新版本」等于给「反复写新版本」
/// 开配额后门。
///
/// 同时服务两个读取点，保证口径一致：
/// - 控制面 `GET /cp/v1/usage` 的 `used_bytes`；
/// - 数据面写路径配额判定（`QuotaFilter` 的「已用量 + 本次 body vs 用户总配额」）。
///
/// 只读 dp 库、不参与事务；GC 回收内容后对应的字节不再计入（口径是「现在占着多少」）。
/// 被删 cid 的数据在 GC 回收前仍计入（与「用量不承诺立刻收敛」一致）。
@Component
public class SlotBytesUsage implements UserByteUsage {

    private final SlotStorage storage;

    public SlotBytesUsage(SlotStorage storage) {
        this.storage = storage;
    }

    @Override
    public long usedBytes(String username) {
        return this.storage.totalBytes(username);
    }

    @Override
    public long usedCidBytes(String username, String cid) {
        return this.storage.totalBytes(username, cid);
    }
}
