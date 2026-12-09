package top.bcw2.slotsync.gc;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.TombstoneRepository.Tombstone;
import top.bcw2.slotsync.storage.SlotStorage;

/// 删除墓碑的消费者：把控制面删掉的 cid/账号在数据面留下的数据收干净。
///
/// 契约（`api-reference/control-plane-v1.md` §3）：
/// - 控制面删 cid/注销账号时，同一事务内写墓碑 + 吊销 token + 删命名空间；
///   凭证即时失效、数据即刻不可见（控制面读不到，数据面还在库里）；
/// - 数据面的物理回收由 GC 异步做，**最长一个 GC 周期**；
/// - 墓碑保留到净化确认：清完再复核一次，还有残留就留着，下轮再收——这样
///   「清完那一刻又落进来一笔迟到写入」不会变成没人认领的 orphan。
///
/// 顺序是 **先清数据 → 复核残留 → 干净才删墓碑**。反过来（先删墓碑再清）会让清理
/// 窗口里的写入漏网，且没有墓碑就没有下一轮的线索。
///
/// 写侧的迟到拦截不在这里：数据面写入前查控制面 `client_namespace`，命名空间已删就
/// 404（见 `dp.NamespaceCidChecker`）。这里只管已经落库的数据。
@Service
public class TombstoneGc {

    private static final Logger log = LoggerFactory.getLogger(TombstoneGc.class);

    private final TombstoneRepository tombstones;

    private final SlotStorage storage;

    public TombstoneGc(TombstoneRepository tombstones, SlotStorage storage) {
        this.tombstones = tombstones;
        this.storage = storage;
    }

    /// 净化一轮：逐个墓碑清数据面数据 → 复核残留 → 干净才删墓碑。
    ///
    /// 返回本轮的统计（清掉的墓碑数 / 保留待下一轮的墓碑数）。
    public PurgeReport purgeOnce() {
        int cleared = 0;
        int kept = 0;
        for (Tombstone tombstone : this.tombstones.list()) {
            try {
                purge(tombstone);
            } catch (RuntimeException ex) {
                // 清不动就留着墓碑，下轮再试；一个墓碑失败不挡其他墓碑。
                log.warn("tombstone gc: purge failed for user={} cid={}: {}",
                        tombstone.userId(), tombstone.cid(), ex.toString());
                kept++;
                continue;
            }
            if (residue(tombstone) == 0) {
                this.tombstones.delete(tombstone.userId(), tombstone.cid());
                cleared++;
            } else {
                // 复核仍有残留：清理期间又落进来数据，墓碑留着下轮再收。
                log.warn("tombstone gc: residue left for user={} cid={}", tombstone.userId(), tombstone.cid());
                kept++;
            }
        }
        return new PurgeReport(cleared, kept);
    }

    /// 定时驱动：一个 GC 周期跑一轮（默认 10 分钟，见 `slotsync.gc.tombstone-interval-ms`）。
    ///
    /// 定时任务里吞掉异常：GC 挂掉不该拖垮整个应用；失败时墓碑还在，下轮继续。
    @Scheduled(fixedDelayString = "${slotsync.gc.tombstone-interval-ms:600000}",
            initialDelayString = "${slotsync.gc.tombstone-initial-delay-ms:60000}")
    public void scheduledPurge() {
        try {
            PurgeReport report = purgeOnce();
            if (report.cleared() > 0 || report.kept() > 0) {
                log.info("tombstone gc: cleared={} kept={}", report.cleared(), report.kept());
            }
        } catch (RuntimeException ex) {
            log.warn("tombstone gc round failed: {}", ex.toString());
        }
    }

    /// 清掉墓碑覆盖的数据面数据。
    ///
    /// cid 级墓碑：清该 cid 下的全部 slot（slot + 版本 + 活动聚合一起删）。
    /// 账号级墓碑（`cid=''`）：清该用户**所有** cid 下的数据——注销账号时各 cid 的
    /// 数据面残留都要收，不能只清一个 cid。
    private void purge(Tombstone tombstone) {
        List<String> cids = tombstone.cid().isEmpty()
                ? this.storage.listCids(tombstone.userId())
                : List.of(tombstone.cid());
        for (String cid : cids) {
            for (String sid : this.storage.listSlotIds(tombstone.userId(), cid)) {
                this.storage.delete(tombstone.userId(), cid, sid);
            }
        }
    }

    /// 复核残留：还有数据就说明清理期间又落进来（迟到写入），墓碑留着下轮再收。
    private int residue(Tombstone tombstone) {
        return tombstone.cid().isEmpty()
                ? this.storage.listCids(tombstone.userId()).size()
                : this.storage.listSlotIds(tombstone.userId(), tombstone.cid()).size();
    }

    /// 一轮净化的结果。
    ///
    /// @param cleared 本轮清干净并删掉墓碑的数量
    /// @param kept 保留待下一轮的墓碑数量（有残留或清理失败）
    public record PurgeReport(int cleared, int kept) {
    }
}
