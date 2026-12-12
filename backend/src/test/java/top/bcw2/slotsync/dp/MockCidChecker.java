package top.bcw2.slotsync.dp;

import java.util.HashSet;
import java.util.Set;

/// 测试替身：默认所有 cid / cid_id 都视为存在；`deny(...)` / `denyId(...)` 列出的视为不存在。
///
/// 生产装配用的是 [NamespaceCidChecker]（查控制面 `client_namespace`），
/// 这个替身只活在测试里，免得有人把它接回生产。
public class MockCidChecker implements CidChecker {

    private final Set<String> denied = new HashSet<>();

    private final Set<String> deniedIds = new HashSet<>();

    /// 把某个 cid 标成「不存在」。
    public MockCidChecker deny(String cid) {
        this.denied.add(cid);
        return this;
    }

    /// 把某个 cid_id 标成「控制面已不再拥有」。
    public MockCidChecker denyId(String cidId) {
        this.deniedIds.add(cidId);
        return this;
    }

    @Override
    public boolean exists(String userId, String cid) {
        return !this.denied.contains(cid);
    }

    @Override
    public boolean existsById(String cidId) {
        return !this.deniedIds.contains(cidId);
    }
}
