package top.bcw2.slotsync.cp.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionIdListener;
import jakarta.servlet.http.HttpSessionListener;

import org.springframework.stereotype.Component;

import top.bcw2.slotsync.common.Timestamps;

/// p1 进程内 WebUI 会话台账。
///
/// 框架的 `HttpSession` 负责认证状态，本类只补充控制面需要的元数据
/// （创建时间 / 最后使用 / UA）与「按用户踢出」能力：
/// 保存 `HttpSession` 引用后可直接 `invalidate()`，不依赖具体容器的 SessionRegistry 实现。
/// 会话销毁/换 id 由 Servlet 事件回调同步，表不会泄漏已失效条目。
/// 事件回调的前提是本类被注册成 Servlet 监听器——Spring 不会自动注册实现了
/// `HttpSessionListener` 的 Bean，漏注册就会攒下一堆已失效的会话（见 `config/SessionListenerConfig`）。
///
/// 单实例语义与 p1 计划一致；持久化会话（Spring Session JDBC）落地后本类由框架存储替代。
@Component
public class SessionService implements HttpSessionListener, HttpSessionIdListener {

    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();

    /// 记录当前请求建立的会话（登录成功、或已登录会话首次被控制面看到）。
    public void track(HttpServletRequest request, String userId) {
        HttpSession session = request.getSession(true);
        track(session, userId, request.getHeader("User-Agent"));
    }

    public void track(HttpSession session, String userId, String userAgent) {
        Instant now = Instant.now();
        String sessionId = session.getId();
        // 登录时的会话固定防护会换 session id。换 id 的事件正常送达时旧键已被 sessionIdChanged
        // 换走；这里先按会话对象把旧键摘掉（事件没送达时的兜底），旧条目沿用，created_at 不重置。
        Entry carried = null;
        for (Map.Entry<String, Entry> entry : this.sessions.entrySet()) {
            if (!entry.getKey().equals(sessionId) && entry.getValue().session() == session) {
                carried = entry.getValue();
            }
        }
        if (carried != null) {
            this.sessions.entrySet().removeIf(entry -> !entry.getKey().equals(sessionId)
                    && entry.getValue().session() == session);
        }
        final Entry previous = carried;
        this.sessions.compute(sessionId, (id, existing) -> {
            Entry base = existing != null ? existing : previous;
            if (base != null && base.userId.equals(userId)) {
                base.lastSeen.set(now.toEpochMilli());
                return base;
            }
            return new Entry(session, userId, now, new AtomicLong(now.toEpochMilli()), trimUserAgent(userAgent));
        });
    }

    /// 每个已认证请求刷新 last_used_at；会话台账里没有则补登记。
    public void touch(HttpServletRequest request, String userId) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return;
        }
        track(session, userId, request.getHeader("User-Agent"));
    }

    public List<SessionInfo> list(String userId) {
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : this.sessions.values()) {
            if (entry.userId.equals(userId)) {
                entries.add(entry);
            }
        }
        entries.sort(Comparator.comparing((Entry entry) -> entry.createdAt).thenComparing(Entry::sessionId));
        List<SessionInfo> result = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            result.add(new SessionInfo(entry.sessionId(), Timestamps.format(entry.createdAt),
                    Timestamps.format(Instant.ofEpochMilli(entry.lastSeen.get())), entry.userAgent));
        }
        return result;
    }

    /// 踢出指定会话；不存在或不属于该用户 → false（端点按 404 处理）。
    public boolean revoke(String userId, String sessionId) {
        Entry found = this.sessions.get(sessionId);
        if (found == null) {
            // 台账键可能落后于会话当前 id：按当前 id 再找一次，列表里给出的 id 照样能踢。
            found = findByCurrentId(userId, sessionId);
        }
        if (found == null || !found.userId.equals(userId)) {
            return false;
        }
        final Entry target = found;
        this.sessions.values().removeIf(candidate -> candidate == target);
        invalidateQuietly(target.session);
        return true;
    }

    /// 按会话当前 id 找台账条目（台账键落后时的兜底）。
    private Entry findByCurrentId(String userId, String sessionId) {
        for (Entry entry : this.sessions.values()) {
            if (entry.userId.equals(userId) && entry.sessionId().equals(sessionId)) {
                return entry;
            }
        }
        return null;
    }

    /// 失效该用户全部会话（改密/注销/删 cid 的级联动作）。
    public void revokeAll(String userId) {
        List<Entry> entries = new ArrayList<>();
        for (Entry entry : this.sessions.values()) {
            if (entry.userId.equals(userId)) {
                entries.add(entry);
            }
        }
        for (Entry entry : entries) {
            // 按条目本身移除：台账键可能落后于会话当前 id，按键移除会漏掉。
            this.sessions.values().removeIf(candidate -> candidate == entry);
            invalidateQuietly(entry.session);
        }
    }

    public void invalidateCurrent(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            invalidateQuietly(session);
        }
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent event) {
        HttpSession session = event.getSession();
        this.sessions.remove(session.getId());
        // 台账键可能落后于会话当前 id：按会话对象一并清掉，别留下已失效的条目。
        this.sessions.entrySet().removeIf(entry -> entry.getValue().session() == session);
    }

    @Override
    public void sessionIdChanged(HttpSessionEvent event, String oldSessionId) {
        Entry entry = this.sessions.remove(oldSessionId);
        if (entry == null) {
            return;
        }
        String newSessionId = event.getSession().getId();
        // 新键上已经有条目就保留先来的那条，别把旧条目盖掉。
        this.sessions.compute(newSessionId, (id, existing) -> existing != null ? existing : entry);
    }

    private static void invalidateQuietly(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyInvalidated) {
            // 会话已经失效：幂等
        }
    }

    private static String trimUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return null;
        }
        return userAgent.length() > 512 ? userAgent.substring(0, 512) : userAgent;
    }

    /// 控制面展示用会话视图（不暴露 JSESSIONID 以外的凭据）。
    public record SessionInfo(String id, String createdAt, String lastUsedAt, String userAgent) {
    }

    private record Entry(HttpSession session, String userId, Instant createdAt, AtomicLong lastSeen,
            String userAgent) {

        String sessionId() {
            return this.session.getId();
        }
    }
}