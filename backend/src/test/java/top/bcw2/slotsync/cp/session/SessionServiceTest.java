package top.bcw2.slotsync.cp.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;

/// WebUI 会话台账的换 id / 销毁语义（control-plane-v1.md §3）。
///
/// 台账是控制面自己维护的进程内 Map，Servlet 事件是它唯一的失效清理途径；
/// 这些用例守住「换了 id 还是一条」「失效即消失」「列表给的 id 一定能踢掉」三条。
class SessionServiceTest {

    private final SessionService sessions = new SessionService();

    @Test
    void trackingASessionListsItUnderItsId() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");

        this.sessions.track(session, "user-1", "curl");

        List<SessionService.SessionInfo> list = this.sessions.list("user-1");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).id()).isEqualTo("s1");
        assertThat(list.get(0).userAgent()).isEqualTo("curl");
    }

    /// 登录时的会话固定防护会换 session id：换完之后台账里仍然只有一条，
    /// 并且用新 id 就能把它踢掉。
    @Test
    void changingTheSessionIdKeepsOneEntryUnderTheNewId() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");
        this.sessions.track(session, "user-1", "curl");

        when(session.getId()).thenReturn("s2");
        this.sessions.sessionIdChanged(new HttpSessionEvent(session), "s1");

        List<SessionService.SessionInfo> list = this.sessions.list("user-1");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).id()).isEqualTo("s2");
        assertThat(this.sessions.revoke("user-1", "s2")).isTrue();
        verify(session).invalidate();
    }

    /// 事件没送达时的兜底：同一条会话换 id 后再登记，旧键不能留着，
    /// 否则列表里会出现两条一模一样的会话。
    @Test
    void trackingTheSameSessionUnderANewIdDoesNotDuplicateIt() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");
        this.sessions.track(session, "user-1", "curl");

        when(session.getId()).thenReturn("s2");
        this.sessions.track(session, "user-1", "curl");

        List<SessionService.SessionInfo> list = this.sessions.list("user-1");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).id()).isEqualTo("s2");
    }

    /// 会话失效（超时 / 被踢）之后条目必须消失：留着就是列表里的幽灵会话。
    @Test
    void destroyingTheSessionRemovesItsEntry() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");
        this.sessions.track(session, "user-1", "curl");

        this.sessions.sessionDestroyed(new HttpSessionEvent(session));

        assertThat(this.sessions.list("user-1")).isEmpty();
    }

    /// 列表里给出的就是会话当前 id，所以按它踢人一定踢得掉，
    /// 即使台账键还落后在旧 id 上。
    @Test
    void revokingByTheCurrentIdWorksEvenWhenTheLedgerKeyIsStale() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");
        this.sessions.track(session, "user-1", "curl");

        when(session.getId()).thenReturn("s2");

        assertThat(this.sessions.revoke("user-1", "s2")).isTrue();
        verify(session).invalidate();
        assertThat(this.sessions.list("user-1")).isEmpty();
    }

    /// 踢别人家的会话 → false（端点按 404 处理），而且不能把人家的会话踢掉。
    @Test
    void revokingAnotherUsersSessionIsRefused() {
        HttpSession session = mock(HttpSession.class);
        when(session.getId()).thenReturn("s1");
        this.sessions.track(session, "user-1", "curl");

        assertThat(this.sessions.revoke("user-2", "s1")).isFalse();
        assertThat(this.sessions.list("user-1")).hasSize(1);
    }

    /// 改密 / 注销 / 删 cid 的级联动作：该用户的会话全失效，别人的不动。
    @Test
    void revokingAllSessionsOnlyAffectsThatUser() {
        HttpSession mine = mock(HttpSession.class);
        when(mine.getId()).thenReturn("s1");
        this.sessions.track(mine, "user-1", "curl");
        HttpSession other = mock(HttpSession.class);
        when(other.getId()).thenReturn("s2");
        this.sessions.track(other, "user-2", "curl");

        this.sessions.revokeAll("user-1");

        assertThat(this.sessions.list("user-1")).isEmpty();
        assertThat(this.sessions.list("user-2")).hasSize(1);
        verify(mine).invalidate();
        verify(other, never()).invalidate();
    }
}
