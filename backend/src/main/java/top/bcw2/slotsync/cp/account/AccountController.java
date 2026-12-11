package top.bcw2.slotsync.cp.account;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.session.SessionService;

/// 账号端点（control-plane-v1.md §2）：注册/登录/注销/当前用户/改密/注销账号。
///
/// JSON 登录与 formLogin 共用同一份 `HttpSession`：
/// 认证成功后把 `SecurityContext` 显式存入 session（`SecurityContextHolderFilter`
/// 不自动保存），principal name 固定为 user_id。
@RestController
@RequestMapping("/cp/v1/account")
public class AccountController {

    private final AccountService accounts;

    private final SessionService sessions;

    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    public AccountController(AccountService accounts, SessionService sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, String>> register(@RequestBody Credentials body) {
        String userId = this.accounts.register(body.email(), body.password());
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("user_id", userId));
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, String>> login(@RequestBody Credentials body, HttpServletRequest request,
            HttpServletResponse response) {
        Authentication authentication = this.accounts.authenticate(body.email(), body.password());
        // 防止会话固定：已有会话先换 id，再写入认证状态。
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        HttpSession session = request.getSession(true);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        this.securityContextRepository.saveContext(context, request, response);
        this.sessions.track(session, authentication.getName(), request.getHeader("User-Agent"));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("user_id", authentication.getName()));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        this.sessions.invalidateCurrent(request);
        SecurityContextHolder.clearContext();
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, String>> me() {
        UserAccount account = this.accounts.require(currentUserId());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "user_id", account.id(),
                        "email", account.email(),
                        "created_at", account.createdAtText()));
    }

    @PutMapping("/password")
    public ResponseEntity<Void> changePassword(@RequestBody ChangePassword body) {
        this.accounts.changePassword(currentUserId(), body.old_password(), body.new_password());
        return ResponseEntity.ok().build();
    }

    @DeleteMapping
    public ResponseEntity<Void> deleteAccount(@RequestBody PasswordConfirmation body) {
        this.accounts.deleteAccount(currentUserId(), body.password());
        return ResponseEntity.ok().build();
    }

    private static String currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw ApiException.unauthorized("session required");
        }
        return authentication.getName();
    }

    /// 注册与登录共用请求体。
    public record Credentials(String email, String password) {
    }

    public record ChangePassword(String old_password, String new_password) {
    }

    public record PasswordConfirmation(String password) {
    }
}