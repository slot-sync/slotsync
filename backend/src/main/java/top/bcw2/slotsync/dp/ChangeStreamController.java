package top.bcw2.slotsync.dp;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;

/// 变更流端点：read 共享包含订阅，前缀授权只收到匹配 sid；撤销即时生效。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/events")
public class ChangeStreamController {
    private final ChangeStreamService streams;
    private final SharingAccessService accessService;

    public ChangeStreamController(ChangeStreamService streams, CidChecker cidChecker) {
        this(streams, cidChecker, SharingAccessService.ownerOnly(cidChecker));
    }

    @Autowired
    public ChangeStreamController(ChangeStreamService streams, CidChecker cidChecker,
            SharingAccessService accessService) {
        this.streams = streams;
        this.accessService = accessService;
    }

    @GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> subscribe(@PathVariable String cid) {
        var access = this.accessService.find(cid, null, Permission.READ).orElse(null);
        if (access == null) return ResponseEntity.status(404).build();
        String actor = access.actorId();
        String client = access.clientId();
        String owner = access.ownerId();
        return ResponseEntity.ok().header("X-Accel-Buffering", "no")
                .body(this.streams.subscribe(owner, cid, access::allows,
                        () -> this.accessService.find(actor, client, owner, cid, null, Permission.READ).isPresent()));
    }
}
