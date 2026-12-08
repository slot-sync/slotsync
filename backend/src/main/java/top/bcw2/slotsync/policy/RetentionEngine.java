package top.bcw2.slotsync.policy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.VersionRow;

/// 保留引擎：对一个 slot 的版本做 checkpoint 晋升 + 内容回收（policy-spec-v1.md §2）。
///
/// p1 语义解释（待与团队确认）：`top` 按 **slot 维度**——每个 slot 保留 top 个 checkpoint + latest。
///
/// - 候选：非 latest、创建时间在 window 内、存活时长 ≥ min_age、且（rescan_reclaimed 或未回收）；
/// - 候选按 rank 排序取前 top 晋升 checkpoint（单调）；
/// - GC：非 checkpoint 版本回收内容；checkpoint 仅在 `expire_checkpoint && 窗口外` 时回收；latest 永保留。
/// - 只回收内容字节，元数据保留。
public class RetentionEngine {

    private final SlotStorage storage;

    public RetentionEngine(SlotStorage storage) {
        this.storage = storage;
    }

    /// 扫描一个 cid 下的全部 slot。
    public void scanCid(String userId, String cid, CidPolicy policy, Instant now) {
        Instant windowCutoff = policy.retention().window().cutoff(now);
        for (String sid : storage.listSlotIds(userId, cid)) {
            scanSlot(userId, cid, sid, policy.retention(), windowCutoff, now);
        }
    }

    /// 扫描单个 slot。
    public void scanSlot(String userId, String cid, String sid, RetentionPolicy policy,
            Instant windowCutoff, Instant now) {
        List<VersionRow> versions = storage.listVersionRows(userId, cid, sid);
        if (versions.size() <= 1) {
            return;
        }
        long latestId = versions.get(versions.size() - 1).id();

        // 候选：排除 latest；窗口内、存活 ≥ min_age、未回收（或允许重扫）
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < versions.size() - 1; i++) {
            VersionRow v = versions.get(i);
            Instant replacedAt = versions.get(i + 1).createdAt();
            long aliveMicros = Duration.between(v.createdAt(), replacedAt).toNanos() / 1000L;
            boolean inWindow = !v.createdAt().isBefore(windowCutoff);
            boolean longEnough = aliveMicros >= policy.minAgeMicros();
            boolean eligible = policy.rescanReclaimed() || !v.reclaimed();
            if (inWindow && longEnough && eligible) {
                candidates.add(new Candidate(v, aliveMicros));
            }
        }

        candidates.sort(switch (policy.rank()) {
            case AGE -> Comparator.comparingLong(Candidate::aliveMicros).reversed();
            case RECENCY -> Comparator.comparingLong((Candidate c) -> c.row().id()).reversed();
        });

        List<Long> selected = new ArrayList<>();
        int keep = Math.min(policy.top(), candidates.size());
        for (int i = 0; i < keep; i++) {
            selected.add(candidates.get(i).row().id());
        }
        if (!selected.isEmpty()) {
            storage.markCheckpoints(selected);
        }

        Set<Long> checkpoints = new HashSet<>(selected);
        for (VersionRow v : versions) {
            if (v.checkpoint()) {
                checkpoints.add(v.id());
            }
        }

        List<Long> reclaim = new ArrayList<>();
        for (VersionRow v : versions) {
            if (v.id() == latestId) {
                continue; // latest 永保留
            }
            if (checkpoints.contains(v.id())) {
                if (policy.expireCheckpoint() && v.createdAt().isBefore(windowCutoff)) {
                    reclaim.add(v.id());
                }
            } else {
                reclaim.add(v.id());
            }
        }
        if (!reclaim.isEmpty()) {
            storage.reclaimContents(reclaim);
        }
    }

    private record Candidate(VersionRow row, long aliveMicros) {
    }
}
