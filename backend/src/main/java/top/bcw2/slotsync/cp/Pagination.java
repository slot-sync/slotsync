package top.bcw2.slotsync.cp;

import top.bcw2.slotsync.common.Page;

/// 控制面分页参数解析（control-plane-v1.md §6）。
///
/// 支持两种 query 形态并保持向后兼容：
/// - `?start:end=[start]:[end]`（文档原始形态，参数名含冒号）；
/// - `?start=&end=`（既有 HistoryController 形态）。
/// 两者都缺省 → 返回 null，调用方只回 `total`。
public final class Pagination {

    private Pagination() {
    }

    public static Page parse(String range, Integer start, Integer end) {
        if (range != null) {
            return Page.parse(range);
        }
        if (start == null && end == null) {
            return null;
        }
        int from = start == null ? 0 : start;
        int to = end == null ? Integer.MAX_VALUE : end;
        return new Page(from, to);
    }
}