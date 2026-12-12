package top.bcw2.slotsync.cp.account;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

import top.bcw2.slotsync.cp.session.SessionService;

/// 「认证成功之后怎么落地会话」的唯一实现：密码登录与 passkey 登录共用。
///
/// `SecurityContextHolderFilter` 不会自动把上下文写回 session，所以要显式保存；
/// 并且先 `changeSessionId()` 防会话固定，再记一条会话行供会话管理页使用。
@Component
public class SessionEstablisher {

    private final SessionService sessions;

    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    public SessionEstablisher(SessionService sessions) {
        this.sessions = sessions;
    }

    public void establish(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        HttpSession session = request.getSession(true);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        this.securityContextRepository.saveContext(context, request, response);
        this.sessions.track(session, authentication.getName(), request.getHeader("User-Agent"));
    }
}