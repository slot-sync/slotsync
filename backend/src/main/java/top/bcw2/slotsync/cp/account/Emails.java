package top.bcw2.slotsync.cp.account;

import java.util.Locale;
import java.util.regex.Pattern;

import top.bcw2.slotsync.cp.ApiException;

/// 邮箱归一化与格式校验。
///
/// 只做协议级校验（非空、形态、长度）；验证发信与可投递性属 p1 之后的安全套件。
/// 唯一性判断一律使用 normalize 后的小写串（DB 唯一索引建在 email_normalized 上）。
public final class Emails {

    private static final Pattern SHAPE = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private static final int MAX_LENGTH = 320;

    private Emails() {
    }

    public static String normalize(String email) {
        if (email == null) {
            throw ApiException.invalid("email is required");
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw ApiException.invalid("email is required");
        }
        if (normalized.length() > MAX_LENGTH || !SHAPE.matcher(normalized).matches()) {
            throw ApiException.invalid("invalid email address");
        }
        return normalized;
    }
}