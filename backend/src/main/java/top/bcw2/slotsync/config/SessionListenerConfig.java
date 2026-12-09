package top.bcw2.slotsync.config;

import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import top.bcw2.slotsync.cp.session.SessionService;

/// 把 WebUI 会话台账注册成 Servlet 监听器。
///
/// Spring **不会**自动把实现了 `HttpSessionListener` / `HttpSessionIdListener` 的 Bean
/// 注册给 Servlet 容器（只有 `ServletContextInitializer` 一类才会自动注册）。
/// 漏掉这次注册的后果：容器不回调 `sessionDestroyed` / `sessionIdChanged`，
/// 台账里攒下一堆已失效的会话（列表里是幽灵会话），并且登录换 id 之后
/// 同一条会话会在列表里出现两次（旧键没被换走）。
///
/// 台账自己被 Spring 当普通 Bean 管理（`cp/session/SessionService`），
/// 这里只把同一个实例挂给容器，避免出现两个互不知情的台账。
@Configuration
public class SessionListenerConfig {

    @Bean
    public ServletListenerRegistrationBean<SessionService> sessionListenerRegistration(SessionService sessions) {
        return new ServletListenerRegistrationBean<>(sessions);
    }
}
