package top.bcw2.slotsync.storage;

import java.time.LocalDate;

/// 热力图的一天：日期 + 当天活动次数（该用户/该 cid 下所有 slot 的 `slot_heat.hits` 汇总）。
public record HeatmapDay(LocalDate date, long count) {
}
