package top.bcw2.slotsync.common;

import org.springframework.util.StringUtils;

/// 登录回跳参数：登录页用它记住「认证成功后要去的地址」。
///
/// OAuth 授权端点未登录时把浏览器重定向到登录页，并把原请求（`/oauth2/authorize?...`）
/// 放进这个参数；登录成功后回到原请求，授权流才能继续。
public final class ContinueTarget {

    /// 参数名（query/form 皆可）。
    public static final String PARAMETER = "continue";

    private ContinueTarget() {
    }

    /// 是否是站内相对地址（防止开放重定向）。
    ///
    /// 只接受以单个 `/` 开头的路径：`//evil.com` 与 `/\evil.com` 这类协议相对/反斜杠
    /// 变体都会被浏览器当成站外地址，必须挡掉；控制字符与 CRLF 一并拒绝。
    public static boolean isLocal(String target) {
        if (!StringUtils.hasText(target)) {
            return false;
        }
        if (!target.startsWith("/") || target.startsWith("//") || target.startsWith("/\\")) {
            return false;
        }
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return !target.contains("\\");
    }
}
