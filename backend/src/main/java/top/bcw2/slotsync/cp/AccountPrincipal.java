package top.bcw2.slotsync.cp;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/// 控制面控制器读取当前用户（principal name = user_id）。
public final class AccountPrincipal {

    private AccountPrincipal() {
    }

    /// 未认证/匿名 → 401；安全链正常时不会走到这里，保留以防直连 controller 测试。
    public static String currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw ApiException.unauthorized("session required");
        }
        return authentication.getName();
    }
}