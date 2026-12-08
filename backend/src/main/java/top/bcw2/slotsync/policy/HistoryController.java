package top.bcw2.slotsync.policy;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionPage;

/// 历史浏览 API（control-plane-v1.md §4）。
///
/// 端点路径在控制面 `/cp/v1`，但数据（`slot_version`）归 W1；本类放在 W1 拥有的 policy 包以避免改动
/// W2 的 cp 包，路径仍由 cp 安全链（session 认证）保护。若团队希望归入 cp 包，移动本类即可。
@RestController
@RequestMapping("/cp/v1/clients/{cid}/slots/{sid}/versions")
public class HistoryController {

    private final SlotStorage storage;

    public HistoryController(SlotStorage storage) {
        this.storage = storage;
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    /// 版本列表：按版本号升序，`?start=&end=` 左闭右开；slot 已删除 → 404。
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String cid, @PathVariable String sid,
            @RequestParam(value = "start", required = false) Integer start,
            @RequestParam(value = "end", required = false) Integer end) {
        String user = currentUser();
        if (start == null && end == null) {
            VersionPage page = storage.listVersions(user, cid, sid, 0, 0);
            if (page.total() == 0) {
                return slotNotFound();
            }
            return ResponseEntity.ok(new VersionListResponse(List.of(), page.total()));
        }
        int from = start == null ? 0 : start;
        int to = end == null ? Integer.MAX_VALUE : end;
        if (from < 0 || to < from) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "invalid start:end range"));
        }
        VersionPage page = storage.listVersions(user, cid, sid, from, to - from);
        if (page.total() == 0) {
            return slotNotFound();
        }
        return ResponseEntity.ok(new VersionListResponse(page.items(), page.total()));
    }

    /// 按版本读值：body=value（opaque bytes）；内容已回收 → 410；版本不存在 → 404。
    @GetMapping("/{version}")
    public ResponseEntity<?> get(@PathVariable String cid, @PathVariable String sid,
            @PathVariable long version) {
        String user = currentUser();
        VersionContent result = storage.getVersion(user, cid, sid, version);
        if (result.status() == VersionContent.Status.NOT_FOUND) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new ApiError("not_found", "version does not exist"));
        }
        if (result.status() == VersionContent.Status.RECLAIMED) {
            return ResponseEntity.status(HttpStatus.GONE)
                    .body(new ApiError("gone", "version content has been reclaimed"));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(result.content() == null ? new byte[0] : result.content());
    }

    private static ResponseEntity<ApiError> slotNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError("not_found", "slot does not exist"));
    }
}
