package top.bcw2.slotsync.metadata;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/// 某一时刻的 slot 元数据快照。
///
/// `slots` 构造时按 `(userId, cid, sid)` 排序并复制成不可变列表：快照的相等性只取决于 slot 列表，
/// 因此连续两次采样 `slots.equals(previous.slots)` 即可判断「与上次一样」，采样时间本身不参与比较。
public record MetadataSnapshot(Instant sampledAt, List<ArchivedSlotMetadata> slots) {

    public static final Comparator<ArchivedSlotMetadata> SLOT_ORDER = Comparator
            .comparing(ArchivedSlotMetadata::userId)
            .thenComparing(ArchivedSlotMetadata::cid)
            .thenComparing(ArchivedSlotMetadata::sid);

    public MetadataSnapshot {
        Objects.requireNonNull(sampledAt, "sampledAt");
        Objects.requireNonNull(slots, "slots");
        List<ArchivedSlotMetadata> sorted = new ArrayList<>(slots);
        sorted.sort(SLOT_ORDER);
        slots = List.copyOf(sorted);
    }
}
