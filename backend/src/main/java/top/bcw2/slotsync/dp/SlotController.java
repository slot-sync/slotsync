package top.bcw2.slotsync.dp;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.common.ContentIntegrity;
import top.bcw2.slotsync.cp.sharing.ShareRepository;
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.policy.LazyRetentionScanner;
import top.bcw2.slotsync.storage.AttributedSlotStorage;
import top.bcw2.slotsync.storage.PreconditionFailedException;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionRef;
import top.bcw2.slotsync.storage.WritePrecondition;

/// 数据面 slot 读写。每次请求先解析 owner；共享授权只改变寻址和权限，
/// ETag/版本/条件写语义与 owner 自己访问完全一致。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/slots")
public class SlotController {
    private final SlotStorage storage;
    private final QuotaProperties quotaProperties;
    private final DpListProperties listProperties;
    private final LazyRetentionScanner lazyScanner;
    private final ChangeEventPublisher events;
    private final SharingAccessService accessService;
    private final ShareRepository shares;

    public SlotController(SlotStorage storage, CidChecker cidChecker, QuotaProperties quotaProperties,
            DpListProperties listProperties, LazyRetentionScanner lazyScanner, ChangeEventPublisher events) {
        this(storage, cidChecker, quotaProperties, listProperties, lazyScanner, events,
                SharingAccessService.ownerOnly(cidChecker), null);
    }

    @Autowired
    public SlotController(SlotStorage storage, CidChecker cidChecker, QuotaProperties quotaProperties,
            DpListProperties listProperties, LazyRetentionScanner lazyScanner, ChangeEventPublisher events,
            SharingAccessService accessService, ShareRepository shares) {
        this.storage = storage;
        this.quotaProperties = quotaProperties;
        this.listProperties = listProperties;
        this.lazyScanner = lazyScanner;
        this.events = events;
        this.accessService = accessService;
        this.shares = shares;
    }

    private static ResponseEntity<ApiError> cidNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("cid_not_found", "client namespace does not exist"));
    }

    @PutMapping("/{sid}")
    public ResponseEntity<?> put(@PathVariable String cid, @PathVariable String sid,
            @RequestBody(required = false) byte[] body,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "If-None-Match", required = false) String ifNoneMatch) {
        var access = this.accessService.find(cid, sid, Permission.WRITE).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        WritePrecondition precondition;
        try {
            precondition = WritePrecondition.fromHeaders(ifMatch, ifNoneMatch);
        } catch (IllegalArgumentException ex) {
            return invalidRequest(ex.getMessage());
        }
        byte[] content = body == null ? new byte[0] : body;
        long maxSlotBytes = this.quotaProperties.getMaxObjectBytes();
        if (content.length > maxSlotBytes) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(new ApiError("payload_too_large", "slot content exceeds " + maxSlotBytes + " bytes"));
        }
        VersionRef version;
        try {
            version = this.storage instanceof AttributedSlotStorage attributed
                    ? attributed.put(owner, cid, sid, content, precondition, access.actorId())
                    : this.storage.put(owner, cid, sid, content, precondition);
        } catch (PreconditionFailedException ex) {
            return preconditionFailed();
        } catch (top.bcw2.slotsync.storage.CidGoneException ex) {
            return cidNotFound();
        }
        audit(access, "WRITE", cid, sid, version);
        this.events.upsert(owner, cid, sid, version);
        return ResponseEntity.ok(java.util.Map.of("version", version.version(), "incarnation", version.incarnation()));
    }

    @GetMapping("/{sid}")
    public ResponseEntity<?> get(@PathVariable String cid, @PathVariable String sid,
            @RequestHeader(name = "If-None-Match", required = false) String ifNoneMatch,
            @RequestHeader(name = "If-Match", required = false) String ifMatch) {
        var access = this.accessService.find(cid, sid, Permission.READ).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        if (hasWeak(ifNoneMatch)) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "weak validators are not supported"));
        }
        this.lazyScanner.maybeScan(owner, cid);
        SlotValue value = this.storage.get(owner, cid, sid);
        if (value == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new ApiError("slot_not_found", "slot does not exist"));
        }
        VersionRef version = value.version();
        if (matchesIfNoneMatch(ifNoneMatch, version)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).eTag(version.token()).build();
        }
        byte[] content = value.content() == null ? new byte[0] : value.content();
        return ResponseEntity.ok()
                .eTag(version.token())
                .header("X-Version", String.valueOf(version.version()))
                .header("X-Incarnation", String.valueOf(version.incarnation()))
                .header("X-Slot-SHA256", ContentIntegrity.sha256(content))
                .header("Digest", ContentIntegrity.digestHeader(content))
                .header("X-Actor", value.actorId() == null ? owner : value.actorId())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(content);
    }

    /// Version-bound integrity metadata for the current or a historical version.
    @GetMapping("/{sid}/integrity")
    public ResponseEntity<?> integrity(@PathVariable String cid, @PathVariable String sid,
            @RequestParam(required = false) Long version) {
        var access = this.accessService.find(cid, sid, Permission.READ).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        SlotValue current = this.storage.get(owner, cid, sid);
        if (current == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new ApiError("slot_not_found", "slot does not exist"));
        }
        byte[] content;
        long selected = version == null ? current.version().version() : version;
        String actor;
        if (version == null || selected == current.version().version()) {
            content = current.content() == null ? new byte[0] : current.content();
            actor = current.actorId();
        } else {
            VersionContent historical = this.storage.getVersion(owner, cid, sid, selected);
            if (historical.status() == VersionContent.Status.NOT_FOUND) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new ApiError("not_found", "version does not exist"));
            }
            if (historical.status() == VersionContent.Status.RECLAIMED) {
                return ResponseEntity.status(HttpStatus.GONE)
                        .body(new ApiError("gone", "version content has been reclaimed"));
            }
            content = historical.content();
            actor = historical.actorId();
        }
        return ResponseEntity.ok(new IntegrityResponse("sha-256", ContentIntegrity.sha256(content),
                content.length, selected, current.version().incarnation(), actor == null ? owner : actor));
    }

    public record IntegrityResponse(String algorithm, String sha256, long size, long version,
            long incarnation, String actor_id) {
    }

    private static boolean matchesIfNoneMatch(String header, VersionRef current) {
        if (header == null || header.isBlank()) return false;
        for (String candidate : header.split(",")) {
            String trimmed = candidate.trim();
            if ("*".equals(trimmed)) return true;
            try {
                if (VersionRef.parse(trimmed).equals(current)) return true;
            } catch (IllegalArgumentException ignored) {
                // Invalid or legacy tag: no match, return the current representation.
            }
        }
        return false;
    }

    private static boolean hasWeak(String header) {
        if (header == null || header.isBlank()) return false;
        for (String candidate : header.split(",")) {
            if (candidate.trim().startsWith("W/")) return true;
        }
        return false;
    }

    private static ResponseEntity<ApiError> invalidRequest(String message) {
        return ResponseEntity.badRequest().body(new ApiError("invalid_request", message));
    }

    private static ResponseEntity<ApiError> preconditionFailed() {
        return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED)
                .body(new ApiError("precondition_failed", "precondition failed"));
    }

    @DeleteMapping("/{sid}")
    public ResponseEntity<?> delete(@PathVariable String cid, @PathVariable String sid,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestHeader(name = "If-None-Match", required = false) String ifNoneMatch) {
        var access = this.accessService.find(cid, sid, Permission.DELETE).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        WritePrecondition precondition;
        try {
            precondition = WritePrecondition.fromHeaders(ifMatch, ifNoneMatch);
        } catch (IllegalArgumentException ex) {
            return invalidRequest(ex.getMessage());
        }
        try {
            this.storage.delete(owner, cid, sid, precondition);
        } catch (PreconditionFailedException ex) {
            return preconditionFailed();
        }
        audit(access, "DELETE", cid, sid, null);
        this.events.delete(owner, cid, sid);
        return ResponseEntity.noContent().build();
    }

    @GetMapping
    public ResponseEntity<?> list(@PathVariable String cid,
            @RequestParam(value = "start", required = false) Integer start,
            @RequestParam(value = "end", required = false) Integer end) {
        var access = this.accessService.find(cid, null, Permission.READ).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        this.lazyScanner.maybeScan(owner, cid);
        if (start == null && end == null) {
            SlotPage page = listPage(owner, cid, 0, 0, access);
            return ResponseEntity.ok(new SlotListResponse(List.of(), page.total()));
        }
        int from = start == null ? 0 : start;
        int to = end == null ? Integer.MAX_VALUE : end;
        if (from < 0 || to < from) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "invalid start:end range"));
        }
        int maxListSpan = this.listProperties.getMaxSpan();
        if ((long) to - from > maxListSpan) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "list span exceeds " + maxListSpan));
        }
        SlotPage page = listPage(owner, cid, from, to - from, access);
        return ResponseEntity.ok(new SlotListResponse(page.items(), page.total()));
    }

    private SlotPage listPage(String owner, String cid, int offset, int limit, SharingAccessService.Access access) {
        return access.wholeCid() ? this.storage.list(owner, cid, offset, limit)
                : this.storage.list(owner, cid, offset, limit, access.sidPrefixes());
    }

    private void audit(SharingAccessService.Access access, String action, String cid, String sid, VersionRef version) {
        if (!access.shared() || this.shares == null) return;
        this.shares.audit(action, access.actorId(), access.ownerId(), cid, access.actorId(), access.clientId(), sid,
                version == null ? null : version.version(), version == null ? null : version.incarnation());
    }

    public ResponseEntity<?> put(String cid, String sid, byte[] body) {
        return put(cid, sid, body, null, null);
    }

    public ResponseEntity<?> get(String cid, String sid, String ifNoneMatch) {
        return get(cid, sid, ifNoneMatch, null);
    }

    public ResponseEntity<?> delete(String cid, String sid) {
        return delete(cid, sid, null, null);
    }
}
