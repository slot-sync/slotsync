package top.bcw2.slotsync.cp.account;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import top.bcw2.slotsync.cp.ApiException;

/// 「当前请求的 user_id」的唯一取法。
///
/// principal name 固定为 user_id（见 `AccountController`），所以这里只把
/// 匿名 / 未认证的边界收成 401，避免每个 controller 重复一遍。
public final class CurrentUser {

    private CurrentUser() {
    }

    public static String id() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw ApiException.unauthorized("session required");
        }
        return authentication.getName();
    }
}