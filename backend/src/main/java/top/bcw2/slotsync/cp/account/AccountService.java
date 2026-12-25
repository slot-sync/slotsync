package top.bcw2.slotsync.cp.account;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.admin.AdminService;
import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;
import top.bcw2.slotsync.cp.security.LockoutService;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;

/// 账号注册/登录/改密/注销。
///
/// 密码只以 bcrypt 哈希落库；邮箱先归一化再比较，唯一索引兜住并发注册。
///
/// 登录是「暴力破解防线」的唯一入口：账号维度先查锁（{@link LockoutService}），
/// 密码错误与动态码错误都记一次失败，成功则清零。来源 IP 维度在
/// `AuthAttemptFilter` / `IpAttemptLimiter`，与这里互补而不是替代。
@Service
public class AccountService {

    private static final int MIN_PASSWORD_CHARS = 8;

    /// bcrypt 只取前 72 字节，超长直接拒绝而不是静默截断。
    private static final int MAX_PASSWORD_BYTES = 72;

    private final UserRepository users;

    private final PasswordEncoder passwordEncoder;

    private final TransactionTemplate tx;

    private final TokenRepository tokens;

    private final ClientRepository clients;

    private final SessionService sessions;

    private final LockoutService lockouts;

    private final TotpService totp;

    private final EmailVerificationService emails;

    private final AccountTokenRepository accountTokens;

    private final AuthHardeningProperties properties;

    private final AdminService admins;

    /// 邮箱不存在时也做一次哈希比较，避免用响应时间枚举账号。
    private final String dummyHash;

    public AccountService(UserRepository users, PasswordEncoder passwordEncoder,
            TransactionTemplate cpTransactionTemplate, TokenRepository tokens, ClientRepository clients,
            SessionService sessions, LockoutService lockouts, TotpService totp, EmailVerificationService emails,
            AccountTokenRepository accountTokens, AuthHardeningProperties properties, AdminService admins) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tx = cpTransactionTemplate;
        this.tokens = tokens;
        this.clients = clients;
        this.sessions = sessions;
        this.lockouts = lockouts;
        this.totp = totp;
        this.emails = emails;
        this.accountTokens = accountTokens;
        this.properties = properties;
        this.admins = admins;
        this.dummyHash = passwordEncoder.encode("slotsync-dummy-password");
    }

    /// 注册并返回新账号；邮箱冲突 → 409 conflict。
    ///
    /// 要求邮箱验证时，新账号以「待验证」落库并立即发一封验证信；不要求时直接激活。
    /// 已有账号不会被回溯标记——开关打开只影响此后创建的行。
    public UserAccount register(String email, String password) {
        String normalized = Emails.normalize(email);
        requirePasswordPolicy(password);
        boolean verified = !this.properties.isEmailVerificationRequired();
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        UserAccount draft = new UserAccount(id, normalized, this.passwordEncoder.encode(password), now, verified,
                verified ? now : null, UserAccount.TotpState.none());
        UserAccount account;
        try {
            account = this.tx.execute(status -> {
                // 全新实例的第一次成功注册拥有管理员身份：认领与插入同事务，失败一并回滚。
                boolean first = this.users.claimFirstRegistration() == 1;
                UserAccount created = draft.withAdmin(first);
                this.users.insert(created);
                if (first) {
                    this.users.recordFirstAdmin(id);
                }
                return created;
            });
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("email already registered");
        }
        if (account == null) {
            throw new IllegalStateException("registration transaction returned no account");
        }
        if (!verified) {
            this.emails.sendForNewAccount(account);
        }
        return account;
    }

    /// 校验邮箱密码（以及启用时的动态码）并返回认证对象（principal name = user_id）。
    ///
    /// 待验证账号同样能登录——限制在资源请求上（`EmailVerificationGate`），
    /// 不在凭证获取上。
    public Authentication authenticate(String email, String password, String totpCode) {
        String normalized = Emails.normalize(email);
        UserAccount account = this.users.findByNormalizedEmail(normalized).orElse(null);
        if (account != null) {
            this.lockouts.assertNotLocked(account.id());
        }
        String hash = account == null ? this.dummyHash : account.passwordHash();
        boolean matches = password != null && this.passwordEncoder.matches(password, hash);
        if (account == null || !matches) {
            if (account != null) {
                this.lockouts.recordFailure(account.id());
            }
            throw ApiException.unauthorized("invalid email or password");
        }
        if (account.totp().activated()) {
            if (totpCode == null || totpCode.isBlank()) {
                throw ApiException.totpRequired("two-factor code is required for this account");
            }
            if (!this.totp.verify(account.totp().secret(), totpCode)) {
                this.lockouts.recordFailure(account.id());
                throw ApiException.unauthorized("invalid two-factor code");
            }
        }
        this.lockouts.recordSuccess(account.id());
        return UsernamePasswordAuthenticationToken.authenticated(
                account.id(), null, authorities(account));
    }

    /// passkey 登录通过后建立会话用的认证对象（不经过密码）。
    public Authentication authenticatePasskey(String userId) {
        UserAccount account = require(userId);
        this.lockouts.assertNotLocked(userId);
        this.lockouts.recordSuccess(userId);
        return UsernamePasswordAuthenticationToken.authenticated(
                userId, null, authorities(account));
    }

    /// 当前会话对应的账号；账号已注销 → 401（旧会话不再有效）。
    public UserAccount require(String userId) {
        return this.users.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("account no longer exists"));
    }

    /// 改密：验旧密码 → 更新哈希并吊销全部授权（同一 cp 事务）→ 失效全部会话。
    ///
    /// 会话不是数据库资源，无法与 token 删除同事务；放在事务之后执行，
    /// 事务回滚时不会误踢会话。
    public void changePassword(String userId, String oldPassword, String newPassword) {
        UserAccount account = require(userId);
        if (oldPassword == null || !this.passwordEncoder.matches(oldPassword, account.passwordHash())) {
            throw ApiException.forbidden("old password is incorrect");
        }
        requirePasswordPolicy(newPassword);
        String newHash = this.passwordEncoder.encode(newPassword);
        this.tx.executeWithoutResult(status -> {
            this.users.updatePassword(userId, newHash);
            this.tokens.deleteAll(userId);
        });
        this.sessions.revokeAll(userId);
    }

    /// 重置密码（自服务链接或运维直改数据库之后调用）：不再需要旧密码。
    ///
    /// 与改密同样的级联——吊销全部授权、失效全部会话、清掉待用的验证/重置令牌，
    /// 并解除可能存在的失败锁定（密码变了，旧的失败计数不再有意义）。
    public void resetPassword(String userId, String newPassword) {
        require(userId);
        requirePasswordPolicy(newPassword);
        String newHash = this.passwordEncoder.encode(newPassword);
        this.tx.executeWithoutResult(status -> {
            this.users.updatePassword(userId, newHash);
            this.tokens.deleteAll(userId);
            this.accountTokens.deleteAll(userId);
        });
        this.lockouts.forget(userId);
        this.sessions.revokeAll(userId);
    }

    /// 注销账号：验密码 → 同一事务内删账号 + 吊销全部授权 + 删 cid 命名空间与授权确认
    /// → 失效全部会话。
    ///
    /// 数据面回收由 liveness GC 异步做（issue #12）：cp 删干净命名空间后，
    /// dp 枚举到的每个 cid_id 都会在「问控制面」时得到 false，按账号级删除统一回收。
    public void deleteAccount(String userId, String password) {
        UserAccount account = require(userId);
        if (password == null || !this.passwordEncoder.matches(password, account.passwordHash())) {
            throw ApiException.forbidden("password is incorrect");
        }
        this.tx.executeWithoutResult(status -> {
            this.admins.ensureRemovalKeepsAdmin(userId);
            this.users.deleteById(userId);
            this.admins.purgeUserQuota(userId);
            this.tokens.deleteAll(userId);
            this.tokens.deleteConsents(userId);
            this.clients.deleteAll(userId);
            this.accountTokens.deleteAll(userId);
            this.lockouts.forget(userId);
        });
        this.sessions.revokeAll(userId);
    }

    /// 会话里保存的是登录那一刻的角色；实例管理员身份只有登录/刷新会话之后才进入权限集合。
    private static List<SimpleGrantedAuthority> authorities(UserAccount account) {
        if (account.isAdmin()) {
            return List.of(new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_ADMIN"));
        }
        return List.of(new SimpleGrantedAuthority("ROLE_USER"));
    }

    static void requirePasswordPolicy(String password) {
        if (password == null || password.length() < MIN_PASSWORD_CHARS) {
            throw ApiException.invalid("password must be at least " + MIN_PASSWORD_CHARS + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw ApiException.invalid("password must be at most " + MAX_PASSWORD_BYTES + " bytes");
        }
    }
}
