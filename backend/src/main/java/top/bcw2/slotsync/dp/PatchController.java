package top.bcw2.slotsync.dp;

import java.util.Optional;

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
import top.bcw2.slotsync.oauth.CidScopes;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.StoredVersion;
import top.bcw2.slotsync.storage.VersionContent;

/// 数据面增量读（protocol-v1.md 之外的 #18 补充）：`/patch` 与 `/checkpoint`。
///
/// - `/patch`：客户端带 `base`（本地 checkpoint）与 `current`（本地当前版本）。
///   服务端当前版本与之相同 → `304`；能原样转发存储的 delta → `X-Encoding: zstd-patch`；
///   否则降级为全量（`X-Encoding: full`）。
/// - `/checkpoint`：返回当前 base checkpoint 的全量，供客户端作为后续 patch 的字典。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/slots/{sid}")
public class PatchController {

    private final SlotStorage storage;
    private final CidChecker cidChecker;

    public PatchController(SlotStorage storage, CidChecker cidChecker) {
        this.storage = storage;
        this.cidChecker = cidChecker;
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    private static boolean cidExists(String user, String cid, CidChecker cidChecker) {
        return CidScopes.isCid(cid) && cidChecker.exists(user, cid);
    }

    private static ResponseEntity<ApiError> cidNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("cid_not_found", "client namespace does not exist"));
    }

    private static ResponseEntity<ApiError> slotNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("slot_not_found", "slot does not exist"));
    }

    @GetMapping("/patch")
    public ResponseEntity<?> patch(@PathVariable String cid, @PathVariable String sid,
            @RequestParam("base") long base, @RequestParam("current") long current) {
        String user = currentUser();
        if (!cidExists(user, cid, this.cidChecker)) {
            return cidNotFound();
        }
        SlotValue value = this.storage.get(user, cid, sid);
        if (value == null) {
            return slotNotFound();
        }
        long serverVersion = value.version();
        if (current == serverVersion) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).build();
        }
        Optional<StoredVersion> stored = this.storage.storedVersion(user, cid, sid, serverVersion);
        if (stored.isPresent()
                && "zstd_delta".equals(stored.get().encoding())
                && stored.get().baseVersion() != null
                && stored.get().baseVersion() == base) {
            return ResponseEntity.ok()
                    .header("X-Encoding", "zstd-patch")
                    .header("X-Base-Version", String.valueOf(stored.get().baseVersion()))
                    .header("X-Value-Version", String.valueOf(serverVersion))
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(stored.get().stored());
        }
        return ResponseEntity.ok()
                .header("X-Encoding", "full")
                .header("X-Value-Version", String.valueOf(serverVersion))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(value.content() == null ? new byte[0] : value.content());
    }

    @GetMapping("/checkpoint")
    public ResponseEntity<?> checkpoint(@PathVariable String cid, @PathVariable String sid) {
        String user = currentUser();
        if (!cidExists(user, cid, this.cidChecker)) {
            return cidNotFound();
        }
        if (this.storage.get(user, cid, sid) == null) {
            return slotNotFound();
        }
        Optional<Long> checkpoint = this.storage.latestCheckpoint(user, cid, sid);
        if (checkpoint.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        }
        VersionContent content = this.storage.getVersion(user, cid, sid, checkpoint.get());
        if (content.content() == null) {
            return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
        }
        return ResponseEntity.ok()
                .header("X-Version", String.valueOf(checkpoint.get()))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(content.content());
    }
}
