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
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.policy.CidPolicySource;

/// 数据面策略只读端点（protocol-v1.md §1）：`GET /dp/v1/clients/{cid}/policy`。
///
/// body = cid 策略 JSON（原样返回，不重排）；cid 不存在或已删除 → 404 `cid_not_found`。
/// 需要 `client:{cid}:read` scope（由 `/dp/**` 链的 CidScopeAuthorizationManager 判定）。
@RestController
@RequestMapping("/dp/v1/clients/{cid}/policy")
public class PolicyController {

    private final CidPolicySource policySource;

    public PolicyController(CidPolicySource policySource) {
        this.policySource = policySource;
    }

    private static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    @GetMapping
    public ResponseEntity<?> get(@PathVariable String cid) {
        Optional<String> policy = this.policySource.policyJson(currentUser(), cid);
        if (policy.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(new ApiError("cid_not_found", "client namespace does not exist"));
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(policy.get());
    }
}
