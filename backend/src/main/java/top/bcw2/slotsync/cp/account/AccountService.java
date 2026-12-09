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
import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;

/// 账号注册/登录（p1 裸邮箱密码）。
///
/// 密码只以 bcrypt 哈希落库；邮箱先归一化再比较，唯一索引兜住并发注册。
/// 改密/注销的级联操作在后续小节，本类当前只负责建立与读取身份。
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

    private final TombstoneRepository tombstones;

    private final SessionService sessions;

    /// 邮箱不存在时也做一次哈希比较，避免用响应时间枚举账号。
    private final String dummyHash;

    public AccountService(UserRepository users, PasswordEncoder passwordEncoder,
            TransactionTemplate cpTransactionTemplate, TokenRepository tokens, ClientRepository clients,
            TombstoneRepository tombstones, SessionService sessions) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tx = cpTransactionTemplate;
        this.tokens = tokens;
        this.clients = clients;
        this.tombstones = tombstones;
        this.sessions = sessions;
        this.dummyHash = passwordEncoder.encode("slotsync-dummy-password");
    }

    /// 注册并返回新 user_id；邮箱冲突 → 409 conflict。
    public String register(String email, String password) {
        String normalized = Emails.normalize(email);
        requirePasswordPolicy(password);
        String id = UUID.randomUUID().toString();
        UserAccount account = new UserAccount(id, normalized, this.passwordEncoder.encode(password), Instant.now());
        try {
            this.tx.executeWithoutResult(status -> this.users.insert(account));
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("email already registered");
        }
        return id;
    }

    /// 校验邮箱密码并返回认证对象（principal name = user_id）。
    public Authentication authenticate(String email, String password) {
        String normalized = Emails.normalize(email);
        UserAccount account = this.users.findByNormalizedEmail(normalized).orElse(null);
        String hash = account == null ? this.dummyHash : account.passwordHash();
        boolean matches = password != null && this.passwordEncoder.matches(password, hash);
        if (account == null || !matches) {
            throw ApiException.unauthorized("invalid email or password");
        }
        return UsernamePasswordAuthenticationToken.authenticated(
                account.id(), null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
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

    /// 注销账号：验密码 → 同一事务内删账号 + 吊销全部授权 + 删 cid 命名空间与授权确认
    /// + 写账号级墓碑 → 失效全部会话。
    ///
    /// 墓碑只覆盖数据面（slots/versions）的迟到写入；控制面自己的行在这个事务里就删干净，
    /// 免得注销之后还留着用户的 cid、策略和授权确认。
    public void deleteAccount(String userId, String password) {
        UserAccount account = require(userId);
        if (password == null || !this.passwordEncoder.matches(password, account.passwordHash())) {
            throw ApiException.forbidden("password is incorrect");
        }
        this.tx.executeWithoutResult(status -> {
            this.users.deleteById(userId);
            this.tokens.deleteAll(userId);
            this.tokens.deleteConsents(userId);
            this.clients.deleteAll(userId);
            this.tombstones.insert(userId, null);
        });
        this.sessions.revokeAll(userId);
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