package top.bcw2.slotsync.cp.token;

import java.time.Instant;
import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.Page;
import top.bcw2.slotsync.common.PageResponse;
import top.bcw2.slotsync.common.Timestamps;
import top.bcw2.slotsync.cp.AccountPrincipal;
import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.Pagination;

/// token 生命周期管理（control-plane-v1.md §3）：列出本人活跃 token、单条吊销。
///
/// 只暴露元数据，不返回任何 token 明文；`label` 是 token 颁发时请求里的设备标识
/// （`token_label` 表），客户端没带就是 null——不猜、不补默认值。
@RestController
@RequestMapping("/cp/v1/tokens")
public class TokenController {

    private final TokenRepository tokens;

    public TokenController(TokenRepository tokens) {
        this.tokens = tokens;
    }

    @GetMapping
    public PageResponse<TokenView> list(
            @RequestParam(name = "start:end", required = false) String range,
            @RequestParam(name = "start", required = false) Integer start,
            @RequestParam(name = "end", required = false) Integer end) {
        String userId = AccountPrincipal.currentUserId();
        Page page = Pagination.parse(range, start, end);
        List<TokenRepository.TokenRow> all = this.tokens.listActive(userId, Instant.now());
        if (page == null) {
            return new TokenListResponse(List.of(), all.size());
        }
        int from = Math.min(page.start(), all.size());
        int to = Math.min(page.end(), all.size());
        List<TokenView> items = all.subList(from, to).stream().map(TokenController::view).toList();
        return new TokenListResponse(items, all.size());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revoke(@PathVariable String id) {
        if (!this.tokens.delete(AccountPrincipal.currentUserId(), id)) {
            throw ApiException.notFound("token does not exist");
        }
        return ResponseEntity.noContent().build();
    }

    private static TokenView view(TokenRepository.TokenRow row) {
        return new TokenView(row.id(), format(row.createdAt()), format(row.lastUsedAt()),
                row.label(), row.scopes());
    }

    /// 时间戳字段缺值时为 null（例如 token 从未被使用过 → last_used_at 为 null）。
    private static String format(Instant instant) {
        return instant == null ? null : Timestamps.format(instant);
    }

    /// `GET /cp/v1/tokens` 条目：`{id, created_at, last_used_at, label, scopes}`。
    public record TokenView(String id, String created_at, String last_used_at, String label, List<String> scopes) {
    }

    /// `{"tokens": [...], "total": N}`。
    public static final class TokenListResponse extends PageResponse<TokenView> {

        public TokenListResponse(List<TokenView> items, long total) {
            super("tokens", items, total);
        }
    }
}