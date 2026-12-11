package top.bcw2.slotsync.cp.session;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.Page;
import top.bcw2.slotsync.common.PageResponse;
import top.bcw2.slotsync.cp.AccountPrincipal;
import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.Pagination;

/// WebUI 会话管理（control-plane-v1.md §3）：列出本人活跃会话、踢出单条。
///
/// 与 token 管理平行：会话是框架 `HttpSession`，token 是 OAuth 授权记录，两套凭证不混管。
@RestController
@RequestMapping("/cp/v1/sessions")
public class SessionController {

    private final SessionService sessions;

    public SessionController(SessionService sessions) {
        this.sessions = sessions;
    }

    @GetMapping
    public PageResponse<SessionView> list(
            @RequestParam(name = "start:end", required = false) String range,
            @RequestParam(name = "start", required = false) Integer start,
            @RequestParam(name = "end", required = false) Integer end) {
        String userId = AccountPrincipal.currentUserId();
        Page page = Pagination.parse(range, start, end);
        List<SessionService.SessionInfo> all = this.sessions.list(userId);
        if (page == null) {
            return new SessionListResponse(List.of(), all.size());
        }
        int from = Math.min(page.start(), all.size());
        int to = Math.min(page.end(), all.size());
        List<SessionView> items = all.subList(from, to).stream()
                .map(info -> new SessionView(info.id(), info.createdAt(), info.lastUsedAt(), info.userAgent()))
                .toList();
        return new SessionListResponse(items, all.size());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String id) {
        if (!this.sessions.revoke(AccountPrincipal.currentUserId(), id)) {
            throw ApiException.notFound("session does not exist");
        }
        return ResponseEntity.noContent().build();
    }

    /// `GET /cp/v1/sessions` 条目：`{id, created_at, last_used_at, user_agent}`。
    public record SessionView(String id, String created_at, String last_used_at, String user_agent) {
    }

    /// `{"sessions": [...], "total": N}`。
    public static final class SessionListResponse extends PageResponse<SessionView> {

        public SessionListResponse(List<SessionView> items, long total) {
            super("sessions", items, total);
        }
    }
}