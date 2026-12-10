package top.bcw2.slotsync.cp;

import java.time.LocalDate;
import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.storage.HeatmapDay;
import top.bcw2.slotsync.storage.SlotStorage;

/// 同步活动热力图：`GET /cp/v1/heatmap`。
///
/// 返回最近 N 天的按天活动次数（`slot_heat` 聚合的 `{date, count}`），WebUI 用它渲染 7×N 热力格。
/// 只读聚合表、不扫版本元数据（backend-design §2.1）；`cid` 可选，缺省为该用户全部 cid。
///
/// 契约（W1 定，W3-C 接）：`{"days": [{"date": "YYYY-MM-DD", "count": N}, ...]}`，
/// 缺省区间为最近 84 天（12 周）。
@RestController
public class HeatmapController {

    private static final int DEFAULT_DAYS = 84; // 12 周

    private final SlotStorage storage;

    public HeatmapController(SlotStorage storage) {
        this.storage = storage;
    }

    @GetMapping("/cp/v1/heatmap")
    public HeatmapResponse heatmap(
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(required = false) String cid) {
        LocalDate to = end == null ? LocalDate.now() : LocalDate.parse(end);
        LocalDate from = start == null ? to.minusDays(DEFAULT_DAYS - 1) : LocalDate.parse(start);
        List<HeatmapDay> days = this.storage.heatmap(AccountPrincipal.currentUserId(), cid, from, to);
        return new HeatmapResponse(days);
    }

    /// `{"days": [{date, count}]}`。
    public record HeatmapResponse(List<HeatmapDay> days) {
    }
}
