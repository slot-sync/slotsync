package top.bcw2.slotsync.dp;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import top.bcw2.slotsync.oauth.CidScopes;

/// 变更流端点（protocol-v1.md §6）：`GET /dp/v1/clients/{cid}/events`。
///
/// 需 `client:{cid}:read`（由 `/dp/**` 链的 CidScopeAuthorizationManager 判定）。
/// cid 不存在或已删除 → 连接时即 404（不是 `fatal` 帧）。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/events")
public class ChangeStreamController {

    private final ChangeStreamService streams;
    private final CidChecker cidChecker;

    public ChangeStreamController(ChangeStreamService streams, CidChecker cidChecker) {
        this.streams = streams;
        this.cidChecker = cidChecker;
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    @GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> subscribe(@PathVariable String cid) {
        String user = currentUser();
        if (!CidScopes.isCid(cid) || !this.cidChecker.exists(user, cid)) {
            return ResponseEntity.status(404).build();
        }
        return ResponseEntity.ok()
                .header("X-Accel-Buffering", "no")
                .body(this.streams.subscribe(user, cid));
    }
}
