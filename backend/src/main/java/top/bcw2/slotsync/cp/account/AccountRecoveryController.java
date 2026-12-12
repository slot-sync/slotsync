package top.bcw2.slotsync.cp.account;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/// 账号恢复与验证端点：邮箱验证、自助重置、改邮箱、两步验证。
///
/// 全部挂在 `/cp/v1/account` 下，与登录/注册同一命名空间；其中「持链接确认」的
/// 两个入口不需要已有会话（链接本身就是凭据），其余需要。
@RestController
@RequestMapping("/cp/v1/account")
public class AccountRecoveryController {

    private final EmailVerificationService emails;

    private final PasswordResetService resets;

    private final EmailChangeService emailChanges;

    private final TotpService totp;

    public AccountRecoveryController(EmailVerificationService emails, PasswordResetService resets,
            EmailChangeService emailChanges, TotpService totp) {
        this.emails = emails;
        this.resets = resets;
        this.emailChanges = emailChanges;
        this.totp = totp;
    }

    @PostMapping("/verify-email")
    public ResponseEntity<Void> verifyEmail(@RequestBody TokenBody body) {
        this.emails.verify(body.token());
        return ResponseEntity.noContent().build();
    }

    /// 重发验证信。无论地址是否存在都回 202；重复请求过多 → 429。
    @PostMapping("/verify-email/resend")
    public ResponseEntity<Void> resendVerification(@RequestBody EmailBody body) {
        this.emails.resend(body.email());
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    /// 请求重置信。始终 202——「有没有这个账号」不从这里泄漏。
    @PostMapping("/password-reset")
    public ResponseEntity<Void> requestReset(@RequestBody EmailBody body) {
        this.resets.request(body.email());
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    @PostMapping("/password-reset/confirm")
    public ResponseEntity<Void> confirmReset(@RequestBody ResetBody body) {
        this.resets.confirm(body.token(), body.new_password());
        return ResponseEntity.noContent().build();
    }

    /// 改邮箱第一步：往新地址发确认信。
    @PostMapping("/email-change")
    public ResponseEntity<Void> requestEmailChange(@RequestBody EmailChangeBody body) {
        this.emailChanges.request(CurrentUser.id(), body.new_email());
        return ResponseEntity.status(HttpStatus.ACCEPTED).build();
    }

    /// 改邮箱第二步：持新地址收到的链接确认（确认即验证）。
    @PostMapping("/email-change/confirm")
    public ResponseEntity<Void> confirmEmailChange(@RequestBody TokenBody body) {
        this.emailChanges.confirm(body.token());
        return ResponseEntity.noContent().build();
    }

    /// 两步验证第一步：生成密钥，用户把 secret 或 otpauth URI 录进认证器。
    @PostMapping("/totp/enroll")
    public TotpService.Enrollment enrollTotp() {
        return this.totp.enroll(CurrentUser.id());
    }

    /// 两步验证第二步：回填一次动态码，证明认证器配好了。
    @PostMapping("/totp/activate")
    public ResponseEntity<Void> activateTotp(@RequestBody TotpCodeBody body) {
        this.totp.activate(CurrentUser.id(), body.code());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/totp/disable")
    public ResponseEntity<Void> disableTotp(@RequestBody PasswordConfirmation body) {
        this.totp.disable(CurrentUser.id(), body.password());
        return ResponseEntity.noContent().build();
    }

    public record TokenBody(String token) {
    }

    public record EmailBody(String email) {
    }

    public record EmailChangeBody(String new_email) {
    }

    public record ResetBody(String token, String new_password) {
    }

    public record TotpCodeBody(String code) {
    }

    public record PasswordConfirmation(String password) {
    }
}