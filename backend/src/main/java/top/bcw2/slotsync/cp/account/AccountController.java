package top.bcw2.slotsync.cp.account;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.session.SessionService;

/// 账号端点（control-plane-v1.md §2）：注册/登录/注销/当前用户/改密/注销账号。
///
/// JSON 登录与 formLogin 共用同一份 `HttpSession`；认证成功后把 `SecurityContext`
/// 显式存入 session（`SecurityContextHolderFilter` 不自动保存），principal name
/// 固定为 user_id。登录响应带 `email_verified`，WebUI 据此决定是否弹「待验证」模态。
@RestController
@RequestMapping("/cp/v1/account")
public class AccountController {

    private final AccountService accounts;

    private final SessionService sessions;

    private final SessionEstablisher sessionEstablisher;

    public AccountController(AccountService accounts, SessionService sessions,
            SessionEstablisher sessionEstablisher) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.sessionEstablisher = sessionEstablisher;
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Credentials body) {
        UserAccount account = this.accounts.register(body.email(), body.password());
        return ResponseEntity.status(HttpStatus.CREATED).body(
                Map.of("user_id", account.id(), "email_verified", account.emailVerified(),
                        "is_admin", account.isAdmin()));
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody Credentials body, HttpServletRequest request,
            HttpServletResponse response) {
        Authentication authentication = this.accounts.authenticate(body.email(), body.password(), body.totp_code());
        this.sessionEstablisher.establish(authentication, request, response);
        UserAccount account = this.accounts.require(authentication.getName());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "user_id", account.id(),
                        "email_verified", account.emailVerified(),
                        "is_admin", account.isAdmin()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        this.sessions.invalidateCurrent(request, response);
        SecurityContextHolder.clearContext();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me() {
        UserAccount account = this.accounts.require(CurrentUser.id());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_id", account.id());
        body.put("email", account.email());
        body.put("created_at", account.createdAtText());
        body.put("email_verified", account.emailVerified());
        body.put("totp_enabled", account.totp().activated());
        body.put("is_admin", account.isAdmin());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @PutMapping("/password")
    public ResponseEntity<Void> changePassword(@RequestBody ChangePassword body) {
        this.accounts.changePassword(CurrentUser.id(), body.old_password(), body.new_password());
        return ResponseEntity.ok().build();
    }

    @DeleteMapping
    public ResponseEntity<Void> deleteAccount(@RequestBody PasswordConfirmation body) {
        this.accounts.deleteAccount(CurrentUser.id(), body.password());
        return ResponseEntity.ok().build();
    }

    /// 注册与登录共用请求体；`totp_code` 只在账号启用了两步验证时才需要。
    public record Credentials(String email, String password, String totp_code) {
    }

    public record ChangePassword(String old_password, String new_password) {
    }

    public record PasswordConfirmation(String password) {
    }
}
