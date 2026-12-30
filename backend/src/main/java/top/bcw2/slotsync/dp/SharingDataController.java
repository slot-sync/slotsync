package top.bcw2.slotsync.dp;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.sharing.ShareRepository;
import top.bcw2.slotsync.cp.sharing.SharingService;

/// Bearer-token sharing API used by slotsyncjs. Namespace/share administration
/// still requires the owner; the DP scope filter additionally requires cid read/write.
@RestController
@RequestMapping("/dp/v1")
public class SharingDataController {
    public record ShareRequest(String email, String client_id, String sid_prefix,
            Boolean read, Boolean write, Boolean delete) {
        SharingService.ShareInput input() {
            return new SharingService.ShareInput(email, client_id, sid_prefix,
                    Boolean.TRUE.equals(read), Boolean.TRUE.equals(write), Boolean.TRUE.equals(delete));
        }
    }

    private final SharingService sharing;

    public SharingDataController(SharingService sharing) {
        this.sharing = sharing;
    }

    private static String user() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null ? "anonymous" : authentication.getName();
    }

    @GetMapping("/shared")
    public List<ShareRepository.Share> incoming() {
        return this.sharing.incoming(user());
    }

    @GetMapping("/clients/{cid}/shares")
    public List<ShareRepository.Share> outgoing(@PathVariable String cid) {
        return this.sharing.outgoing(user(), cid);
    }

    @PostMapping("/clients/{cid}/shares")
    public ShareRepository.Share grant(@PathVariable String cid, @RequestBody ShareRequest request) {
        return this.sharing.grant(user(), cid, request.input());
    }

    @DeleteMapping("/clients/{cid}/shares/{shareId}")
    public ResponseEntity<Void> revoke(@PathVariable String cid, @PathVariable String shareId) {
        this.sharing.revoke(user(), cid, shareId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/clients/{cid}/shares/audit")
    public List<ShareRepository.Audit> audit(@PathVariable String cid) {
        return this.sharing.audit(user(), cid);
    }
}
