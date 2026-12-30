package top.bcw2.slotsync.dp;

import java.util.Optional;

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
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.StoredVersion;
import top.bcw2.slotsync.storage.VersionContent;
import top.bcw2.slotsync.storage.VersionRef;

/// Shared-aware delta/checkpoint reads with the existing version semantics.
@RestController
@RequestMapping("/dp/v1/clients/{cid}/slots/{sid}")
public class PatchController {
    private final SlotStorage storage;
    private final SharingAccessService accessService;

    public PatchController(SlotStorage storage, CidChecker cidChecker) {
        this(storage, cidChecker, SharingAccessService.ownerOnly(cidChecker));
    }

    @Autowired
    public PatchController(SlotStorage storage, CidChecker cidChecker, SharingAccessService accessService) {
        this.storage = storage;
        this.accessService = accessService;
    }

    private static ResponseEntity<ApiError> cidNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("cid_not_found", "client namespace does not exist"));
    }

    private static ResponseEntity<ApiError> slotNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError("slot_not_found", "slot does not exist"));
    }

    @GetMapping("/patch")
    public ResponseEntity<?> patch(@PathVariable String cid, @PathVariable String sid,
            @RequestParam("base") String baseToken, @RequestParam("current") String currentToken) {
        var access = this.accessService.find(cid, sid, Permission.READ).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        VersionRef base;
        VersionRef current;
        try {
            base = VersionRef.parse(baseToken);
            current = VersionRef.parse(currentToken);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest()
                    .body(new ApiError("invalid_request", "base/current must be <incarnation>:<version>"));
        }
        SlotValue value = this.storage.get(owner, cid, sid);
        if (value == null) return slotNotFound();
        VersionRef serverVersion = value.version();
        if (current.equals(serverVersion)) return ResponseEntity.status(HttpStatus.NOT_MODIFIED).build();
        Optional<StoredVersion> stored = this.storage.storedVersion(owner, cid, sid, serverVersion.version());
        if (stored.isPresent() && "zstd_delta".equals(stored.get().encoding())
                && stored.get().baseVersion() != null && base.version() == stored.get().baseVersion()
                && base.incarnation() == stored.get().incarnation()) {
            return ResponseEntity.ok().header("X-Encoding", "zstd-patch")
                    .header("X-Base-Version", new VersionRef(stored.get().incarnation(), stored.get().baseVersion()).token())
                    .header("X-Value-Version", serverVersion.token())
                    .contentType(MediaType.APPLICATION_OCTET_STREAM).body(stored.get().stored());
        }
        return ResponseEntity.ok().header("X-Encoding", "full")
                .header("X-Value-Version", serverVersion.token())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(value.content() == null ? new byte[0] : value.content());
    }

    @GetMapping("/checkpoint")
    public ResponseEntity<?> checkpoint(@PathVariable String cid, @PathVariable String sid) {
        var access = this.accessService.find(cid, sid, Permission.READ).orElse(null);
        if (access == null) return cidNotFound();
        String owner = access.ownerId();
        SlotValue current = this.storage.get(owner, cid, sid);
        if (current == null) return slotNotFound();
        Optional<Long> checkpoint = this.storage.latestCheckpoint(owner, cid, sid);
        if (checkpoint.isEmpty()) return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        VersionContent content = this.storage.getVersion(owner, cid, sid, checkpoint.get());
        if (content.content() == null) return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        return ResponseEntity.ok().header("X-Version", new VersionRef(current.version().incarnation(), checkpoint.get()).token())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(content.content());
    }
}
