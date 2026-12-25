package top.bcw2.slotsync.cp.session;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.util.StringUtils;

import top.bcw2.slotsync.common.ContinueTarget;

/// formLogin 成功后的会话登记：默认登录页建立的会话也要出现在 `/cp/v1/sessions`。
public final class SessionTrackingSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {

    private final SessionService sessions;

    public SessionTrackingSuccessHandler(SessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws ServletException, IOException {
        this.sessions.track(request, response, authentication.getName());
        super.onAuthenticationSuccess(request, response, authentication);
    }

    /// 优先回 `continue` 指定的地址（登录页带来的「登录前要去哪」）。
    ///
    /// 授权端点未登录时把原请求放进 `continue`；表单登录成功后必须回到它，
    /// 否则授权流断在登录页。非站内地址一律忽略（开放重定向防护）。
    @Override
    protected String determineTargetUrl(HttpServletRequest request, HttpServletResponse response) {
        String target = request.getParameter(ContinueTarget.PARAMETER);
        if (StringUtils.hasText(target) && ContinueTarget.isLocal(target)) {
            return target;
        }
        return super.determineTargetUrl(request, response);
    }
}