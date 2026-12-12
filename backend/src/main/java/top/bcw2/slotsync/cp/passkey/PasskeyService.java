package top.bcw2.slotsync.cp.passkey;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.account.Emails;
import top.bcw2.slotsync.cp.account.UserAccount;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.cp.security.PasskeyProperties;

/// passkey 的注册（attestation `none`）与登录（ES256 断言）。
///
/// passkey 是**替代密码的登录方式**，不是第二因子：登记之后可以只用 passkey 登录；
/// 丢失认证器时用「密码 + TOTP」回到账号，再换一枚新的 passkey。
///
/// 挑战值由 controller 放在 `HttpSession` 里（一条会话一个进行中的仪式），
/// 这里的每个方法都要求调用方传入期望挑战，验签逻辑在 {@link WebAuthn}。
@Service
public class PasskeyService {

    /// 仪式超时（毫秒）：与 challenge TTL 同量级，浏览器据此决定何时放弃。
    private static final int TIMEOUT_MILLIS = 60_000;

    private final PasskeyCredentialRepository credentials;

    private final UserRepository users;

    private final PasskeyProperties properties;

    private final SecureRandom random = new SecureRandom();

    private Clock clock = Clock.systemUTC();

    public PasskeyService(PasskeyCredentialRepository credentials, UserRepository users,
            PasskeyProperties properties) {
        this.credentials = credentials;
        this.users = users;
        this.properties = properties;
    }

    /// 注册选项：挑战 + RP 信息 + 已有的凭证（用于让浏览器拒绝重复登记同一枚）。
    public RegistrationOptions registrationOptions(String userId) {
        UserAccount account = this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
        String challenge = newChallenge();
        List<CredentialDescriptor> exclude = this.credentials.findByUser(userId).stream()
                .map(credential -> new CredentialDescriptor("public-key", credential.credentialId()))
                .toList();
        return new RegistrationOptions(challenge,
                new Rp(this.properties.getRpId(), this.properties.getRpName()),
                new User(Base64Url.encode(account.id().getBytes(StandardCharsets.UTF_8)), account.email(),
                        account.email()),
                List.of(new CredentialParameter("public-key", WebAuthn.ALG_ES256)),
                TIMEOUT_MILLIS,
                "none",
                exclude,
                new AuthenticatorSelection(null, "preferred", false, "preferred"));
    }

    /// 校验注册响应并落库。`label` 是用户给这枚认证器起的名字（可空）。
    public PasskeyCredential completeRegistration(String userId, String label, String clientDataJson,
            String attestationObject, String expectedChallenge) {
        WebAuthn.Registration registration = WebAuthn.verifyRegistration(clientDataJson, attestationObject,
                expectedChallenge, this.properties.getRpId(), this.properties.getOrigins());
        if (this.credentials.findById(registration.credentialId()).isPresent()) {
            throw ApiException.conflict("passkey is already registered");
        }
        PasskeyCredential credential = new PasskeyCredential(registration.credentialId(), userId,
                label == null || label.isBlank() ? "passkey" : label.trim(), registration.publicKey(),
                registration.algorithm(), registration.signCount(), registration.transports(),
                this.clock.instant(), null);
        this.credentials.insert(credential);
        return credential;
    }

    public List<PasskeyCredential> list(String userId) {
        return this.credentials.findByUser(userId);
    }

    public void delete(String userId, String credentialId) {
        if (!this.credentials.delete(credentialId, userId)) {
            throw ApiException.notFound("passkey not found");
        }
    }

    /// 登录选项。给了邮箱且账号存在时把它的凭证列出来（避免用户先输用户名再选设备），
    /// 否则留空由认证器做可发现凭证流程。
    public AuthenticationOptions authenticationOptions(String email) {
        List<CredentialDescriptor> allow = List.of();
        if (email != null && !email.isBlank()) {
            UserAccount account = this.users.findByNormalizedEmail(Emails.normalize(email)).orElse(null);
            if (account != null) {
                allow = this.credentials.findByUser(account.id()).stream()
                        .map(credential -> new CredentialDescriptor("public-key", credential.credentialId()))
                        .toList();
            }
        }
        return new AuthenticationOptions(newChallenge(), this.properties.getRpId(), TIMEOUT_MILLIS, allow,
                "preferred");
    }

    /// 校验断言并返回凭证所有者（user_id）；签名计数器随后单调更新。
    public String completeAuthentication(String credentialId, String clientDataJson, String authenticatorData,
            String signature, String expectedChallenge) {
        PasskeyCredential credential = this.credentials.findById(credentialId)
                .orElseThrow(() -> ApiException.unauthorized("unknown passkey"));
        long signCount = WebAuthn.verifyAssertion(clientDataJson, authenticatorData, signature, expectedChallenge,
                this.properties.getRpId(), this.properties.getOrigins(), credential);
        this.credentials.touch(credentialId, signCount, this.clock.instant());
        return credential.userId();
    }

    private String newChallenge() {
        byte[] bytes = new byte[32];
        this.random.nextBytes(bytes);
        return Base64Url.encode(bytes);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    public record Rp(String id, String name) {
    }

    public record User(String id, String name, String displayName) {
    }

    public record CredentialParameter(String type, int alg) {
    }

    public record CredentialDescriptor(String type, String id) {
    }

    public record AuthenticatorSelection(String authenticatorAttachment, String residentKey,
            boolean requireResidentKey, String userVerification) {
    }

    public record RegistrationOptions(String challenge, Rp rp, User user, List<CredentialParameter> pubKeyCredParams,
            int timeout, String attestation, List<CredentialDescriptor> excludeCredentials,
            AuthenticatorSelection authenticatorSelection) {
    }

    public record AuthenticationOptions(String challenge, String rpId, int timeout,
            List<CredentialDescriptor> allowCredentials, String userVerification) {
    }
}