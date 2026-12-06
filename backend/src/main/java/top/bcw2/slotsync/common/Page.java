package top.bcw2.slotsync.common;

/// `start:end` 分页参数（四流共享，改动需四流会签）。
///
/// GT：`protocol-v1.md` §1「列表响应与分页」、`control-plane-v1.md` §6：
/// query `start:end` 为**左闭右开** `[start, end)`，按各端点规定的
/// 排序键取下标区间；`total` 恒为当前总条目数（不受分页影响）；
/// **缺省 start:end 时只返回总条目数（数组为空）**。
///
/// 本类只解析与校验区间形状，不承载排序键（排序归各端点，见 GT）。
/// 解析失败抛 [IllegalArgumentException]，由端点侧转 400 invalid_request。
public record Page(int start, int end) {

    public Page {
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("invalid start:end range [" + start + ", " + end + ")");
        }
    }

    /// 解析 query 原文 `"start:end"`；`null` 表示缺省（调用方据此只回 total）。
    public static Page parse(String raw) {
        if (raw == null) {
            return null;
        }
        int colon = raw.indexOf(':');
        if (colon < 0) {
            throw new IllegalArgumentException("expected start:end, got: " + raw);
        }
        try {
            return new Page(Integer.parseInt(raw.substring(0, colon)), Integer.parseInt(raw.substring(colon + 1)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("expected integers in start:end, got: " + raw, e);
        }
    }

    /// 区间长度（end - start），供调用方截取列表。
    public int size() {
        return end - start;
    }
}