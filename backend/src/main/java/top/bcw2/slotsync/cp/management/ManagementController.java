package top.bcw2.slotsync.cp.management;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;
import top.bcw2.slotsync.cp.security.LockoutService;
import top.bcw2.slotsync.cp.security.LockoutView;

/// 管理端点（control-plane-v1.md §3）：列出被锁账号、手工解锁。
///
/// 这是 issue 里「management-side unlock entry」的后端一半；管理员面板的界面属于
/// 另一个 issue。认证用一次性配置的运维令牌（`X-Operator-Token`），与用户会话、
/// OAuth 客户端都无关——面板挂掉也还能用 curl 解锁。
///
/// 令牌没配就整体 404：未部署的面板不应该在公网上留下一个可探测的端点。
@RestController
@RequestMapping("/cp/v1/management")
public class ManagementController {

    private static final String OPERATOR_TOKEN_HEADER = "X-Operator-Token";

    private final LockoutService lockouts;

    private final AuthHardeningProperties properties;

    public ManagementController(LockoutService lockouts, AuthHardeningProperties properties) {
        this.lockouts = lockouts;
        this.properties = properties;
    }

    @GetMapping("/lockouts")
    public List<Map<String, Object>> lockedAccounts(HttpServletRequest request) {
        authorize(request);
        return this.lockouts.lockedAccounts().stream().map(this::describe).toList();
    }

    @PostMapping("/lockouts/{userId}/unlock")
    public ResponseEntity<Void> unlock(@PathVariable String userId, HttpServletRequest request) {
        authorize(request);
        this.lockouts.unlock(userId, "operator");
        return ResponseEntity.noContent().build();
    }

    private void authorize(HttpServletRequest request) {
        String configured = this.properties.getOperatorToken();
        if (configured == null || configured.isBlank()) {
            throw ApiException.notFound("management endpoints are not enabled");
        }
        String presented = request.getHeader(OPERATOR_TOKEN_HEADER);
        if (presented == null
                || !MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8),
                        presented.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.unauthorized("invalid operator token");
        }
    }

    private Map<String, Object> describe(LockoutView view) {
        return Map.of(
                "user_id", view.userId(),
                "email", view.email(),
                "locked_until", view.lockedUntilText());
    }
}