package top.bcw2.slotsync.gc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.config.GcProperties;
import top.bcw2.slotsync.dp.CidChecker;
import top.bcw2.slotsync.metadata.ArchivedSlotMetadata;
import top.bcw2.slotsync.metadata.MetadataArchiveService;
import top.bcw2.slotsync.storage.LivenessStore;
import top.bcw2.slotsync.storage.LivenessStore.CidIdentity;

/// 数据面 liveness GC（issue #12）：替换「墓碑 + 清数据 + 复核 + 删墓碑」旧链路。
///
/// 旧链路的洞：写已经读过控制面、随后控制面删除提交、GC 复核干净并删掉墓碑，最后一笔写才落库——
/// 墓碑没了，以后也没有任何一轮知道它，数据永远是孤儿。把墓碑留久一点只是假设「检查到提交」
/// 有上界，而协议层没有这个上界。
///
/// 新模型下数据面自己记身份（`cid_liveness.cid_id`），GC：
/// 1. **只枚举** `cid_liveness` / `slot_incarnation`，不扫数据行；
/// 2. 逐个 `cid_id` 问控制面「还拥有这个身份吗」（[CidChecker#existsById]）；
///    cid 删除、账号级删除都会让答案变成 false；
/// 3. 死掉的身份在**一个 dp 事务**里按「子 → 父」删除；约束拒绝/死锁/锁超时一律回滚，
///    下轮重试（与瞬时失败同一套处理）；
/// 4. 用户主动删除的 slot（`retired=1`）也在这里物理回收；数据行留到这一轮，
///    是为了让并发写/读在 retire 提交后还能安全看到旧快照。
/// 5. 归档文件 I/O 不在数据库事务内：事务只写 outbox，提交后在事务外消费。
///
/// 晚期写入：删除提交后仍可能有一笔已经通过控制面检查的写落下来。它最多给死身份补一行
/// `cid_liveness`（有界、不再增长），下一轮 GC 会把它清掉。
@Service
public class LivenessGc {

    private static final Logger log = LoggerFactory.getLogger(LivenessGc.class);

    private final LivenessStore liveness;
    private final CidChecker cidChecker;
    private final TransactionTemplate tx;
    private final MetadataArchiveService archive;

    /// 单轮最多回收多少个 retired incarnation（避免一轮 GC 长时间占锁）。
    private final int maxIncarnationsPerRound;

    public LivenessGc(LivenessStore liveness, CidChecker cidChecker, TransactionTemplate dpTransactionTemplate,
            GcProperties gcProperties, MetadataArchiveService archive) {
        this.liveness = liveness;
        this.cidChecker = cidChecker;
        this.tx = dpTransactionTemplate;
        this.archive = archive;
        this.maxIncarnationsPerRound = gcProperties.getLivenessMaxIncarnationsPerRound();
    }

    /// 回收一轮：先清死身份，再清用户已删除的 slot。
    ///
    /// 一条失败不挡其他条；失败的留给下一轮。
    public PurgeReport purgeOnce() {
        int identities = 0;
        int incarnations = 0;
        int kept = 0;

        for (CidIdentity identity : this.liveness.identities()) {
            try {
                if (!this.cidChecker.existsById(identity.cidId()) && purgeIdentity(identity)) {
                    identities++;
                }
            } catch (RuntimeException ex) {
                log.warn("liveness gc: purge identity failed for user={} cid={} cid_id={}: {}",
                        identity.userId(), identity.cid(), identity.cidId(), ex.toString());
                kept++;
            }
        }

        for (Long incarnationId : this.liveness.retiredIncarnations(this.maxIncarnationsPerRound)) {
            try {
                if (reclaimIncarnation(incarnationId)) {
                    incarnations++;
                }
            } catch (RuntimeException ex) {
                log.warn("liveness gc: reclaim incarnation failed for id={}: {}",
                        incarnationId, ex.toString());
                kept++;
            }
        }
        kept += flushArchiveOutbox();
        return new PurgeReport(identities, incarnations, kept);
    }

    /// 定时驱动：一个 GC 周期跑一轮（默认 10 分钟，见 `slotsync.gc.liveness-interval-ms`）。
    ///
    /// 调度注册见 [top.bcw2.slotsync.config.GcSchedulingConfig]。
    ///
    /// 定时任务里吞掉异常：GC 挂掉不该拖垮整个应用；失败的身份还在，下轮继续。
    public void scheduledPurge() {
        try {
            PurgeReport report = purgeOnce();
            if (report.identities() > 0 || report.incarnations() > 0 || report.kept() > 0) {
                log.info("liveness gc: identities={} incarnations={} kept={}",
                        report.identities(), report.incarnations(), report.kept());
            }
        } catch (RuntimeException ex) {
            log.warn("liveness gc round failed: {}", ex.toString());
        }
    }

    /// 回收一个已死身份：锁 liveness 行 → **在事务内复核** → 子 → 父删除。
    ///
    /// 复核是必须的：枚举与删除之间用户可能重新注册了同名 cid（新 cid_id），
    /// 此时库里那行的 cid_id 已经变了，不能按旧身份删。
    private boolean purgeIdentity(CidIdentity identity) {
        return Boolean.TRUE.equals(this.tx.execute(status -> {
            Optional<String> locked = this.liveness.lockCid(identity.userId(), identity.cid());
            if (locked.isEmpty() || !locked.get().equals(identity.cidId())) {
                return false;
            }
            if (this.cidChecker.existsById(identity.cidId())) {
                return false; // 期间又注册回来了
            }
            // 归档清理不在事务内做：先写 outbox，提交后在事务外重写/压缩归档文件。
            Instant archivedAt = this.archive.now();
            this.liveness.enqueueArchivePurge(UUID.randomUUID().toString(), identity.userId(),
                    identity.cid(), archivedAt, archivedAt);
            this.liveness.purgeIdentity(identity.cidId());
            this.liveness.deleteCid(identity.userId(), identity.cid());
            return true;
        }));
    }

    /// 回收一个 retired incarnation：与写/删共用 liveness 行的序列化点。
    private boolean reclaimIncarnation(long incarnationId) {
        return Boolean.TRUE.equals(this.tx.execute(status -> {
            Optional<String> cidId = this.liveness.incarnationCidId(incarnationId);
            if (cidId.isEmpty()) {
                return false;
            }
            if (this.liveness.lockCidById(cidId.get()).isEmpty()) {
                return false; // 整个身份已经被上一批回收
            }
            if (!this.liveness.isRetired(incarnationId)) {
                return false;
            }
            // 在物理删除之前读取仍存在的 slot 行，与删除在同一个事务里写入 outbox。
            // 归档文件 I/O 留到提交之后，回滚不会留下幽灵删除记录。
            if (this.archive.isEnabled()) {
                List<ArchivedSlotMetadata> slots = this.archive.captureIncarnation(incarnationId);
                if (!slots.isEmpty()) {
                    List<LivenessStore.OutboxSlot> outboxSlots = slots.stream()
                            .map(slot -> new LivenessStore.OutboxSlot(slot.userId(), slot.cid(), slot.sid(),
                                    slot.version(), slot.incarnation(), slot.size(), slot.updatedAt()))
                            .toList();
                    Instant archivedAt = this.archive.now();
                    this.liveness.enqueueArchiveDeletion(UUID.randomUUID().toString(), outboxSlots,
                            archivedAt, archivedAt);
                }
            }
            this.liveness.purgeIncarnation(incarnationId);
            return true;
        }));
    }

    /// 消费数据库提交后留下的归档 outbox；失败的事件按原顺序留待下轮。
    ///
    /// 事件在事务里已经固定了 archivedAt 与槽位快照，所以重试是幂等的。
    private int flushArchiveOutbox() {
        List<LivenessStore.ArchiveOutboxEvent> events;
        try {
            events = this.liveness.pendingArchiveOutbox(200);
        } catch (RuntimeException ex) {
            log.warn("liveness gc: unable to read archive outbox: {}", ex.toString());
            return 1;
        }
        for (int i = 0; i < events.size(); i++) {
            LivenessStore.ArchiveOutboxEvent event = events.get(i);
            try {
                if ("PURGE".equals(event.kind())) {
                    this.archive.purgeIdentity(event.userId(), event.cid());
                } else if ("DELETION".equals(event.kind())) {
                    List<ArchivedSlotMetadata> slots = event.slots().stream()
                            .map(slot -> new ArchivedSlotMetadata(slot.userId(), slot.cid(), slot.sid(),
                                    slot.version(), slot.incarnation(), slot.size(), slot.updatedAt()))
                            .toList();
                    this.archive.recordDeletion(slots, event.archivedAt());
                } else {
                    throw new IllegalStateException("unknown archive outbox kind: " + event.kind());
                }
                this.liveness.deleteArchiveOutboxEvent(event.eventId());
            } catch (RuntimeException ex) {
                log.warn("liveness gc: archive outbox event {} failed: {}", event.eventId(), ex.toString());
                return events.size() - i;
            }
        }
        return 0;
    }

    /// 一轮回收的结果。
    ///
    /// @param identities 本轮清干净的死身份数
    /// @param incarnations 本轮回收的 retired incarnation 数
    /// @param kept 失败/跳过、留给下轮的数量
    public record PurgeReport(int identities, int incarnations, int kept) {
    }
}
