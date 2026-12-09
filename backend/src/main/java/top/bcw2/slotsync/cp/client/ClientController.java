package top.bcw2.slotsync.cp.client;

import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

import top.bcw2.slotsync.common.Page;
import top.bcw2.slotsync.common.PageResponse;
import top.bcw2.slotsync.cp.AccountPrincipal;
import top.bcw2.slotsync.cp.Pagination;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.oauth.UserByteUsage;
import top.bcw2.slotsync.storage.SlotMeta;
import top.bcw2.slotsync.storage.SlotPage;

/// cid 生命周期、策略与用量（control-plane-v1.md §3）。
///
/// 全部端点要求 WebUI 会话；cid 只属于当前用户，越权一律按不存在处理（404）。
@RestController
@RequestMapping("/cp/v1")
public class ClientController {

    private final ClientService clients;

    private final QuotaProperties quota;

    private final UserByteUsage usage;

    public ClientController(ClientService clients, QuotaProperties quota, UserByteUsage usage) {
        this.clients = clients;
        this.quota = quota;
        this.usage = usage;
    }

    @PostMapping("/clients")
    public ResponseEntity<Void> create(@RequestBody CreateClient body) {
        if (body.cid() == null || body.policy() == null) {
            throw top.bcw2.slotsync.cp.ApiException.invalid("cid and policy are required");
        }
        this.clients.create(AccountPrincipal.currentUserId(), body.cid(), body.policy().toString());
        return ResponseEntity.status(201).build();
    }

    @GetMapping("/clients")
    public PageResponse<ClientService.ClientStats> list(
            @RequestParam(name = "start:end", required = false) String range,
            @RequestParam(name = "start", required = false) Integer start,
            @RequestParam(name = "end", required = false) Integer end) {
        String userId = AccountPrincipal.currentUserId();
        Page page = Pagination.parse(range, start, end);
        long total = this.clients.count(userId);
        if (page == null) {
            return new ClientListResponse(List.of(), total);
        }
        List<ClientService.ClientStats> items = this.clients.list(userId, page.start(), page.size());
        return new ClientListResponse(items, total);
    }

    @DeleteMapping("/clients/{cid}")
    public ResponseEntity<Void> delete(@PathVariable String cid) {
        this.clients.delete(AccountPrincipal.currentUserId(), cid);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/clients/{cid}/policy")
    public ResponseEntity<String> policy(@PathVariable String cid) {
        String json = this.clients.policy(AccountPrincipal.currentUserId(), cid);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    @PutMapping("/clients/{cid}/policy")
    public ResponseEntity<Void> updatePolicy(@PathVariable String cid, @RequestBody String policyJson) {
        this.clients.updatePolicy(AccountPrincipal.currentUserId(), cid, policyJson);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/clients/{cid}/slots")
    public PageResponse<SlotMeta> slots(@PathVariable String cid,
            @RequestParam(name = "start:end", required = false) String range,
            @RequestParam(name = "start", required = false) Integer start,
            @RequestParam(name = "end", required = false) Integer end) {
        String userId = AccountPrincipal.currentUserId();
        Page page = Pagination.parse(range, start, end);
        if (page == null) {
            SlotPage empty = this.clients.slots(userId, cid, 0, 0);
            return new CidSlotListResponse(List.of(), empty.total());
        }
        SlotPage slots = this.clients.slots(userId, cid, page.start(), page.size());
        return new CidSlotListResponse(slots.items(), slots.total());
    }

    @GetMapping("/usage")
    public UsageResponse usage() {
        String userId = AccountPrincipal.currentUserId();
        return new UsageResponse(this.usage.usedBytes(userId), this.quota.getMaxUserBytes());
    }

    /// `POST /cp/v1/clients` 请求体：`{cid, policy}`，policy 为完整策略对象。
    public record CreateClient(String cid, JsonNode policy) {
    }

    /// `{"used_bytes", "quota_bytes"}`。
    public record UsageResponse(long used_bytes, long quota_bytes) {
    }

    /// `{"clients": [...], "total": N}`。
    public static final class ClientListResponse extends PageResponse<ClientService.ClientStats> {

        public ClientListResponse(List<ClientService.ClientStats> items, long total) {
            super("clients", items, total);
        }
    }

    /// `{"slots": [SlotMeta], "total": N}`。
    public static final class CidSlotListResponse extends PageResponse<SlotMeta> {

        public CidSlotListResponse(List<SlotMeta> items, long total) {
            super("slots", items, total);
        }
    }
}