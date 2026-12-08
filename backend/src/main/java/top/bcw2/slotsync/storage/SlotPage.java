package top.bcw2.slotsync.storage;

import java.util.List;

/// 列表结果：当前区间条目 + 当前总条目数（不受分页影响）。
public record SlotPage(List<SlotMeta> items, long total) {
}
