package top.bcw2.slotsync.cp.admin;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.AccountPrincipal;

/// `/cp/v1/admin/**`：实例管理面板（issue #36）。
///
/// 全部端点仅 `ROLE_ADMIN` 可达（SecurityConfig 强制）；非管理员得到 403 `forbidden`。
/// 管理员改的是别人 / 实例级参数，与账号自身的 `/cp/v1/account/**` 自助操作不同。
@RestController
@RequestMapping("/cp/v1/admin")
public class AdminController {

    private final AdminService admins;

    public AdminController(AdminService admins) {
        this.admins = admins;
    }

    @GetMapping("/users")
    public Map<String, Object> listUsers() {
        return this.admins.listUsers();
    }

    @PutMapping("/users/{userId}/role")
    public Map<String, Object> setRole(@PathVariable String userId, @RequestBody RoleRequest body) {
        return this.admins.setAdmin(userId, body.admin());
    }

    @PutMapping("/users/{userId}/quota")
    public Map<String, Object> setUserQuota(@PathVariable String userId,
            @RequestBody UserQuotaRequest body) {
        return this.admins.setUserQuota(userId, body.max_user_bytes());
    }

    @GetMapping("/users/{userId}/cids")
    public Map<String, Object> listCids(@PathVariable String userId) {
        return this.admins.listCids(userId);
    }

    @PutMapping("/users/{userId}/cids/{cid}/quota")
    public Map<String, Object> setCidQuota(@PathVariable String userId, @PathVariable String cid,
            @RequestBody CidQuotaRequest body) {
        return this.admins.setCidQuota(userId, cid, body.max_cid_bytes());
    }

    @GetMapping("/settings")
    public Map<String, Object> settings() {
        return this.admins.settings();
    }

    @PutMapping("/settings")
    public Map<String, Object> updateSettings(@RequestBody Map<String, Object> body) {
        return this.admins.updateSettings(body);
    }

    @GetMapping("/calibration")
    public Map<String, Object> latestCalibration() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("calibration", this.admins.latestCalibration());
        return out;
    }

    @PostMapping("/calibration")
    public Map<String, Object> calibrate() {
        return this.admins.calibrate(AccountPrincipal.currentUserId());
    }

    public record RoleRequest(Boolean admin) {
    }

    public record UserQuotaRequest(Long max_user_bytes) {
    }

    public record CidQuotaRequest(Long max_cid_bytes) {
    }
}
