package top.bcw2.slotsync.dp;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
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
import top.bcw2.slotsync.oauth.CidScopes;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.policy.LazyRetentionScanner;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionRef;

/// 数据面 slot 读写（protocol-v1.md §1）。
///
/// 寻址 = (user, cid, sid)；user 由认证链给出（W1-A 阶段为 stub 固定用户，J2 换真 token）。
/// value 为 opaque bytes。版本号 = `slot_version.id`（数据库自增 id），即 ETag。
/// cid 存在性经 [CidChecker]（接控制面的 `client_namespace`：cid 已删 → 404）。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/slots")
public class SlotController {

    /// 单 slot 内容上限（与配额过滤器的 `slotsync.quota.max-object-bytes` 同一来源）。
    private final SlotStorage storage;
    private final CidChecker cidChecker;
    private final QuotaProperties quotaProperties;
    private final DpListProperties listProperties;
    private final LazyRetentionScanner lazyScanner;
    private final ChangeEventPublisher events;

    public SlotController(SlotStorage storage, CidChecker cidChecker, QuotaProperties quotaProperties,
            DpListProperties listProperties, LazyRetentionScanner lazyScanner,
            ChangeEventPublisher events) {
        this.storage = storage;
        this.cidChecker = cidChecker;
        this.quotaProperties = quotaProperties;
        this.listProperties = listProperties;
        this.lazyScanner = lazyScanner;
        this.events = events;
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    private static ResponseEntity<ApiError> cidNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ApiError("cid_not_found", "client namespace does not exist"));
    }

    /// cid 既要形态合法，也要在本用户下存在。
    ///
    /// 形态非法（不在 `[A-Za-z0-9._-]{1,128}` 内）的 cid 一律按「不存在」处理：
    /// 控制面创建的 cid 必然合法，非法 cid 不可能存在——这样非法 cid 不会在数据面
    /// 留下命名空间。
    ///
    /// 存在性查控制面 `client_namespace`（[NamespaceCidChecker]）：cid 被删之后，
    /// 迟到的写入在这里被拦成 404，不会落进已删除的命名空间。
    private boolean cidExists(String user, String cid) {
        return CidScopes.isCid(cid) && this.cidChecker.exists(user, cid);
    }

    /// 盲写，返回新版本号 `{version, incarnation}`。
    @SuppressWarnings("deprecation")
    @PutMapping("/{sid}")
    public ResponseEntity<?> put(@PathVariable String cid, @PathVariable String sid,
            @RequestBody(required = false) byte[] body) {
        String user = currentUser();
        if (!cidExists(user, cid)) {
            return cidNotFound();
        }
        byte[] content = body == null ? new byte[0] : body;
        long maxSlotBytes = this.quotaProperties.getMaxObjectBytes();
        if (content.length > maxSlotBytes) {
            //                       deprecated use CONTENT_TOO_LARGE instead
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(new ApiError("payload_too_large", "slot content exceeds " + maxSlotBytes + " bytes"));
        }
        VersionRef version;
        try {
            version = storage.put(user, cid, sid, content);
        } catch (top.bcw2.slotsync.storage.CidGoneException ex) {
            // 检查之后、落库之前命名空间被删：与「一开始就不存在」同样按 404 返回。
            return cidNotFound();
        }
        this.events.upsert(user, cid, sid, version);
        return ResponseEntity.ok(java.util.Map.of(
                "version", version.version(),
                "incarnation", version.incarnation()));
    }

    /// 读当前值；`ETag` = `"<incarnation>:<version>"`。
    ///
    /// 支持 `If-None-Match` 条件读（issue #46）：客户端带本地 ETag，值没变直接 `304`，
    /// 单对象条件读替代整轮列表对账。
    @GetMapping("/{sid}")
    public ResponseEntity<?> get(@PathVariable String cid, @PathVariable String sid,
            @RequestHeader(name = "If-None-Match", required = false) String ifNoneMatch) {
        String user = currentUser();
        if (!cidExists(user, cid)) {
            return cidNotFound();
        }
        // 懒扫描补算：读路径在服务前检查保留规则（window < cron 周期且已 due 时补算一轮）。
        this.lazyScanner.maybeScan(user, cid);
        SlotValue value = storage.get(user, cid, sid);
        if (value == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new ApiError("slot_not_found", "slot does not exist"));
        }
        VersionRef version = value.version();
        if (matchesIfNoneMatch(ifNoneMatch, version)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(version.token())
                    .build();
        }
        return ResponseEntity.ok()
                .eTag(version.token())
                .header("X-Version", String.valueOf(version.version()))
                .header("X-Incarnation", String.valueOf(version.incarnation()))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(value.content() == null ? new byte[0] : value.content());
    }

    /// `If-None-Match` 可以是列表、`*`，也可以带 `W/` / 引号；逐项与当前版本比较。
    private static boolean matchesIfNoneMatch(String header, VersionRef current) {
        if (header == null || header.isBlank()) {
            return false;
        }
        for (String candidate : header.split(",")) {
            String trimmed = candidate.trim();
            if ("*".equals(trimmed)) {
                return true;
            }
            try {
                if (VersionRef.parse(trimmed).equals(current)) {
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
                // 非法 / 旧格式 ETag：按不匹配处理，正常回 200。
            }
        }
        return false;
    }

    /// 删除该 slot 全部数据（幂等：无论是否存在均 204）。
    @DeleteMapping("/{sid}")
    public ResponseEntity<?> delete(@PathVariable String cid, @PathVariable String sid) {
        String user = currentUser();
        if (!cidExists(user, cid)) {
            return cidNotFound();
        }
        storage.delete(user, cid, sid);
        this.events.delete(user, cid, sid);
        return ResponseEntity.noContent().build();
    }

    /// 列表：`?start=&end=` 左闭右开；缺省两者时 `slots` 为空、只回 total。
    @GetMapping
    public ResponseEntity<?> list(@PathVariable String cid,
            @RequestParam(value = "start", required = false) Integer start,
            @RequestParam(value = "end", required = false) Integer end) {
        String user = currentUser();
        if (!cidExists(user, cid)) {
            return cidNotFound();
        }
        // 懒扫描补算：读路径在服务前检查保留规则（window < cron 周期且已 due 时补算一轮）。
        this.lazyScanner.maybeScan(user, cid);
        if (start == null && end == null) {
            SlotPage page = storage.list(user, cid, 0, 0);
            return ResponseEntity.ok(new SlotListResponse(List.of(), page.total()));
        }
        int from = start == null ? 0 : start;
        int to = end == null ? Integer.MAX_VALUE : end;
        if (from < 0 || to < from) {
            return ResponseEntity.badRequest().body(new ApiError("invalid_request", "invalid start:end range"));
        }
        // 单次 span 上限（issue #13）：不限制的话客户端可以一次请求任意大的区间。
        int maxListSpan = this.listProperties.getMaxSpan();
        if ((long) to - from > maxListSpan) {
            return ResponseEntity.badRequest()
                    .body(new ApiError("invalid_request", "list span exceeds " + maxListSpan));
        }
        SlotPage page = storage.list(user, cid, from, to - from);
        return ResponseEntity.ok(new SlotListResponse(page.items(), page.total()));
    }
}
