package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// 保留回看窗口（duration，自然时间）。
///
/// 单位仅 `s` / `min` / `h` / `d` / `w` / `mon` / `y`（policy-spec-v1.md §1）；
/// `mon` / `y` 按日历月/年解释（UTC），其余为固定时长。
public record Window(long amount, Unit unit) {

    public enum Unit {
        SECOND,
        MINUTE,
        HOUR,
        DAY,
        WEEK,
        MONTH,
        YEAR
    }

    /// 正整数 + 单位后缀。
    private static final Pattern DURATION = Pattern.compile("^(\\d+)(min|mon|[shdwy])$");

    /// 创建时间早于此时刻的版本落在窗口外。
    public Instant cutoff(Instant now) {
        return switch (unit) {
            case SECOND -> now.minusSeconds(amount);
            case MINUTE -> now.minusSeconds(amount * 60);
            case HOUR -> now.minusSeconds(amount * 3_600);
            case DAY -> now.minusSeconds(amount * 86_400);
            case WEEK -> now.minusSeconds(amount * 7 * 86_400);
            case MONTH -> now.atZone(ZoneOffset.UTC).minusMonths(amount).toInstant();
            case YEAR -> now.atZone(ZoneOffset.UTC).minusYears(amount).toInstant();
        };
    }

    public static Window parse(String text) {
        if (text == null) {
            throw new PolicyValidationException("window is required");
        }
        Matcher m = DURATION.matcher(text.trim());
        if (!m.matches()) {
            throw new PolicyValidationException("invalid window duration: " + text);
        }
        long amount = Long.parseLong(m.group(1));
        if (amount <= 0) {
            throw new PolicyValidationException("window must be a positive integer: " + text);
        }
        Unit unit = switch (m.group(2)) {
            case "s" -> Unit.SECOND;
            case "min" -> Unit.MINUTE;
            case "h" -> Unit.HOUR;
            case "d" -> Unit.DAY;
            case "w" -> Unit.WEEK;
            case "mon" -> Unit.MONTH;
            case "y" -> Unit.YEAR;
            default -> throw new PolicyValidationException("invalid window unit: " + text);
        };
        return new Window(amount, unit);
    }
}
