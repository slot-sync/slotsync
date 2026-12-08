package top.bcw2.slotsync.storage;

import java.util.List;

/// 历史版本分页结果：当前区间条目 + 当前总条目数（不受分页影响）。
public record VersionPage(List<VersionMeta> items, long total) {
}
