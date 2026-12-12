package top.bcw2.slotsync.cp.passkey;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.account.AccountService;
import top.bcw2.slotsync.cp.account.CurrentUser;
import top.bcw2.slotsync.cp.account.SessionEstablisher;

/// passkey 端点：登记（登录后）与「用 passkey 登录」（匿名的两段仪式）。
///
/// 进行中的挑战值放在会话里——挑战必须和发起它的那条会话绑定，
/// 否则攻击者能重放别人的挑战。
@RestController
@RequestMapping("/cp/v1/account")
public class PasskeyController {

    private static final String REGISTER_CHALLENGE = "slotsync.passkey.register.challenge";

    private static final String LOGIN_CHALLENGE = "slotsync.passkey.login.challenge";

    private final PasskeyService passkeys;

    private final AccountService accounts;

    private final SessionEstablisher sessionEstablisher;

    public PasskeyController(PasskeyService passkeys, AccountService accounts,
            SessionEstablisher sessionEstablisher) {
        this.passkeys = passkeys;
        this.accounts = accounts;
        this.sessionEstablisher = sessionEstablisher;
    }

    @PostMapping("/passkeys/options")
    public PasskeyService.RegistrationOptions registrationOptions(HttpSession session) {
        PasskeyService.RegistrationOptions options = this.passkeys.registrationOptions(CurrentUser.id());
        session.setAttribute(REGISTER_CHALLENGE, options.challenge());
        return options;
    }

    @PostMapping("/passkeys")
    public ResponseEntity<Map<String, String>> register(@RequestBody RegistrationBody body, HttpSession session) {
        String challenge = take(session, REGISTER_CHALLENGE);
        PasskeyCredential credential = this.passkeys.completeRegistration(CurrentUser.id(), body.label(),
                body.clientDataJSON(), body.attestationObject(), challenge);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "credential_id", credential.credentialId(),
                "label", credential.label()));
    }

    @GetMapping("/passkeys")
    public ResponseEntity<List<Map<String, String>>> list() {
        List<Map<String, String>> body = this.passkeys.list(CurrentUser.id()).stream()
                .map(credential -> Map.of(
                        "credential_id", credential.credentialId(),
                        "label", credential.label(),
                        "created_at", credential.createdAt().toString()))
                .toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @DeleteMapping("/passkeys/{credentialId}")
    public ResponseEntity<Void> delete(@PathVariable String credentialId) {
        this.passkeys.delete(CurrentUser.id(), credentialId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/passkey/login/options")
    public PasskeyService.AuthenticationOptions loginOptions(@RequestBody(required = false) LoginOptionsBody body,
            HttpSession session) {
        PasskeyService.AuthenticationOptions options = this.passkeys
                .authenticationOptions(body == null ? null : body.email());
        session.setAttribute(LOGIN_CHALLENGE, options.challenge());
        return options;
    }

    @PostMapping("/passkey/login/finish")
    public ResponseEntity<Map<String, String>> loginFinish(@RequestBody FinishBody body, HttpSession session,
            HttpServletRequest request, HttpServletResponse response) {
        String challenge = take(session, LOGIN_CHALLENGE);
        String userId = this.passkeys.completeAuthentication(body.id(), body.clientDataJSON(),
                body.authenticatorData(), body.signature(), challenge);
        Authentication authentication = this.accounts.authenticatePasskey(userId);
        this.sessionEstablisher.establish(authentication, request, response);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("user_id", userId));
    }

    private static String take(HttpSession session, String key) {
        Object value = session.getAttribute(key);
        session.removeAttribute(key);
        if (!(value instanceof String challenge) || challenge.isBlank()) {
            throw ApiException.invalid("passkey ceremony was not started");
        }
        return challenge;
    }

    public record RegistrationBody(String label, String clientDataJSON, String attestationObject) {
    }

    public record LoginOptionsBody(String email) {
    }

    public record FinishBody(String id, String clientDataJSON, String authenticatorData, String signature) {
    }
}