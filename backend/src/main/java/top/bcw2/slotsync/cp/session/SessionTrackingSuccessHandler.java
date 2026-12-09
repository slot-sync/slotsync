package top.bcw2.slotsync.cp.session;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;

/// formLogin 成功后的会话登记：默认登录页建立的会话也要出现在 `/cp/v1/sessions`。
public final class SessionTrackingSuccessHandler extends SavedRequestAwareAuthenticationSuccessHandler {

    private final SessionService sessions;

    public SessionTrackingSuccessHandler(SessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws ServletException, IOException {
        this.sessions.track(request, authentication.getName());
        super.onAuthenticationSuccess(request, response, authentication);
    }
}