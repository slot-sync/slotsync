package top.bcw2.slotsync.cp;

import java.util.List;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.common.ContentIntegrity;
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;
import top.bcw2.slotsync.dp.SharingAccessService;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionMeta;
import top.bcw2.slotsync.storage.VersionPage;

/// 历史浏览 API：read 共享包含历史；版本删除仍由 owner-only 的 StarController 负责。
@RestController
@RequestMapping("/cp/v1/clients/{cid}/slots/{sid}/versions")
public class HistoryController {
    private final SlotStorage storage;
    private final SharingAccessService accessService;

    public HistoryController(SlotStorage storage) {
        this(storage, null);
    }

    @Autowired
    public HistoryController(SlotStorage storage, SharingAccessService accessService) {
        this.storage = storage;
        this.accessService = accessService;
    }

    private SharingAccessService.Access access(String cid, String sid) {
        if (this.accessService != null) return this.accessService.find(cid, sid, Permission.READ).orElse(null);
        String user = SharingAccessService.currentUser();
        return new SharingAccessService.Access(user, user, null, Set.of(""), false);
    }

    @GetMapping
    public ResponseEntity<?> list(@PathVariable String cid, @PathVariable String sid,
            @RequestParam(value = "start", required = false) Integer start,
            @RequestParam(value = "end", required = false) Integer end) {
        var access = access(cid, sid);
        if (access == null) return slotNotFound();
        String owner = access.ownerId();
        if (start == null && end == null) {
            VersionPage page = this.storage.listVersions(owner, cid, sid, 0, 0);
            if (page.total() == 0) return slotNotFound();
            return ResponseEntity.ok(new VersionListResponse(List.of(), page.total()));
        }
        int from = start == null ? 0 : start;
        int to = end == null ? Integer.MAX_VALUE : end;
        if (from < 0 || to < from) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "invalid start:end range"));
        }
        VersionPage page = this.storage.listVersions(owner, cid, sid, from, to - from);
        if (page.total() == 0) return slotNotFound();
        List<VersionMeta> items = page.items().stream().map(meta -> withDigest(owner, cid, sid, meta)).toList();
        return ResponseEntity.ok(new VersionListResponse(items, page.total()));
    }

    private VersionMeta withDigest(String owner, String cid, String sid, VersionMeta meta) {
        if (!meta.content_available()) return meta;
        VersionContent content = this.storage.getVersion(owner, cid, sid, meta.version());
        return content.content() == null ? meta : meta.withDigest(ContentIntegrity.sha256(content.content()));
    }

    @GetMapping("/{version}")
    public ResponseEntity<?> get(@PathVariable String cid, @PathVariable String sid, @PathVariable long version) {
        var access = access(cid, sid);
        if (access == null) return slotNotFound();
        String owner = access.ownerId();
        VersionContent result = this.storage.getVersion(owner, cid, sid, version);
        if (result.status() == VersionContent.Status.NOT_FOUND) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError("not_found", "version does not exist"));
        }
        if (result.status() == VersionContent.Status.RECLAIMED) {
            return ResponseEntity.status(HttpStatus.GONE).body(new ApiError("gone", "version content has been reclaimed"));
        }
        byte[] content = result.content() == null ? new byte[0] : result.content();
        return ResponseEntity.ok()
                .header("X-Slot-SHA256", ContentIntegrity.sha256(content))
                .header("Digest", ContentIntegrity.digestHeader(content))
                .header("X-Actor", result.actorId() == null ? owner : result.actorId())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(content);
    }

    private static ResponseEntity<ApiError> slotNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError("not_found", "slot does not exist"));
    }
}
