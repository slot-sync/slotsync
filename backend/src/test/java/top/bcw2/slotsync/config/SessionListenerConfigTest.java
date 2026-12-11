package top.bcw2.slotsync.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;

import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;

import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;

import top.bcw2.slotsync.cp.session.SessionService;

/// 会话台账必须真的挂给 Servlet 容器：Spring 不会自动注册实现了
/// `HttpSessionListener` 的 Bean，漏注册就收不到销毁 / 换 id 事件。
class SessionListenerConfigTest {

    @Test
    void theLedgerIsRegisteredAsAServletListener() {
        SessionService sessions = mock(SessionService.class);

        ServletListenerRegistrationBean<SessionService> registration =
                new SessionListenerConfig().sessionListenerRegistration(sessions);

        assertThat(registration.getListener()).isSameAs(sessions);
        assertThat(sessions).isInstanceOf(HttpSessionListener.class);
        assertThat(sessions).isInstanceOf(HttpSessionIdListener.class);
    }
}
