package top.bcw2.slotsync.cp.sharing;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.AccountPrincipal;

/// Session-authenticated WebUI sharing API.
@RestController
@RequestMapping("/cp/v1")
public class SharingController {
    public record ShareRequest(String email, String client_id, String sid_prefix,
            Boolean read, Boolean write, Boolean delete) {
        SharingService.ShareInput input() {
            return new SharingService.ShareInput(email, client_id, sid_prefix,
                    Boolean.TRUE.equals(read), Boolean.TRUE.equals(write), Boolean.TRUE.equals(delete));
        }
    }

    private final SharingService sharing;

    public SharingController(SharingService sharing) {
        this.sharing = sharing;
    }

    @GetMapping("/shared")
    public List<ShareRepository.Share> incoming() {
        return this.sharing.incoming(AccountPrincipal.currentUserId());
    }

    @GetMapping("/clients/{cid}/shares")
    public List<ShareRepository.Share> outgoing(@PathVariable String cid) {
        return this.sharing.outgoing(AccountPrincipal.currentUserId(), cid);
    }

    @PostMapping("/clients/{cid}/shares")
    public ShareRepository.Share grant(@PathVariable String cid, @RequestBody ShareRequest request) {
        return this.sharing.grant(AccountPrincipal.currentUserId(), cid, request.input());
    }

    @DeleteMapping("/clients/{cid}/shares/{shareId}")
    public ResponseEntity<Void> revoke(@PathVariable String cid, @PathVariable String shareId) {
        this.sharing.revoke(AccountPrincipal.currentUserId(), cid, shareId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/clients/{cid}/shares/audit")
    public List<ShareRepository.Audit> audit(@PathVariable String cid) {
        return this.sharing.audit(AccountPrincipal.currentUserId(), cid);
    }
}
