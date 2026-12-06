package top.bcw2.slotsync.common;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/// 协议时间格式（四流共享，改动需四流会签）。
///
/// GT：`protocol-v1.md` §1「时间戳」、`control-plane-v1.md` §6：
/// 所有时间戳字段均为 ISO 8601 UTC 字符串，秒精度、`Z` 后缀，
/// 如 `2026-12-04T08:00:00Z`。序列化/反序列化统一走本类，
/// 业务代码不得自拼时间字符串。
public final class Timestamps {

    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ISO_INSTANT;

    private Timestamps() {
    }

    /// Instant → 协议字符串（截断到秒，UTC，Z 后缀）。
    public static String format(Instant instant) {
        return FORMAT.format(instant.truncatedTo(ChronoUnit.SECONDS));
    }

    /// 协议字符串 → Instant。
    public static Instant parse(String text) {
        return Instant.parse(text);
    }
}