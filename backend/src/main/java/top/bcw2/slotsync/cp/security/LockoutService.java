package top.bcw2.slotsync.cp.security;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.common.Timestamps;
import top.bcw2.slotsync.cp.ApiException;

/// 账号级锁定的判定与状态迁移。
///
/// 三件事分开记清楚：
/// - **判定主体是账号**（不是 IP）。IP 维度只看「同一来源连续失败」，账号维度看
///   「这个账号连续失败」——攻击者换 IP 打一个账号，账号维度仍然兜住；
/// - **自动释放与手工解锁共存**：`lockoutAutoRelease=true` 时 locked_until 到期即解锁，
///   `false` 时过期也不放行，必须走管理端解锁。两种模式下 locked_until 都只是
///   「何时可以再试」的标记；
/// - **成功即清零**：认证成功说明是本人，计数与锁定一起清掉。
@Service
public class LockoutService {

    private final AccountLockoutRepository lockouts;

    private final AuthHardeningProperties properties;

    private Clock clock = Clock.systemUTC();

    public LockoutService(AccountLockoutRepository lockouts, AuthHardeningProperties properties) {
        this.lockouts = lockouts;
        this.properties = properties;
    }

    /// 登录前调用：账号处于锁定期 → 423 `login_locked`。
    public void assertNotLocked(String userId) {
        LockoutState state = this.lockouts.find(userId).orElse(null);
        if (state == null || state.lockedUntil() == null) {
            return;
        }
        Instant now = this.clock.instant();
        if (isLockActive(state, now)) {
            throw ApiException.locked("account is locked until "
                    + Timestamps.format(state.lockedUntil())
                    + (this.properties.isLockoutAutoRelease() ? "" : " (manual unlock required)")
                    + "; contact an operator to unlock");
        }
    }

    /// 记一次密码/验证码失败；跨过阈值时立即锁定并抛 423（该次响应就是「被锁」）。
    public void recordFailure(String userId) {
        if (this.properties.getAccountMaxFailures() <= 0) {
            return;
        }
        Instant now = this.clock.instant();
        int failures = this.lockouts.recordFailure(userId, now);
        if (failures >= this.properties.getAccountMaxFailures()) {
            Instant lockedUntil = now.plus(this.properties.getLockoutDuration());
            this.lockouts.lock(userId, lockedUntil);
            throw ApiException.locked("too many failed attempts; account locked until "
                    + Timestamps.format(lockedUntil)
                    + (this.properties.isLockoutAutoRelease() ? "" : " (manual unlock required)"));
        }
    }

    public void recordSuccess(String userId) {
        this.lockouts.reset(userId);
    }

    /// 管理端解锁（运维入口）。未锁定 → 409，避免「以为解了一个不存在的锁」。
    public void unlock(String userId, String actor) {
        LockoutState state = this.lockouts.find(userId).orElse(null);
        if (state == null || state.lockedUntil() == null) {
            throw ApiException.conflict("account is not locked");
        }
        this.lockouts.release(userId, this.clock.instant(), actor);
    }

    /// 管理端列表：只列当前仍然生效的锁定（自动释放模式下过期的锁不再出现）。
    public List<LockoutView> lockedAccounts() {
        Instant now = this.clock.instant();
        return this.lockouts.findLocked().stream()
                .filter(view -> this.properties.isLockoutAutoRelease()
                        ? view.lockedUntil() != null && view.lockedUntil().isAfter(now)
                        : true)
                .toList();
    }

    public LockoutState state(String userId) {
        return this.lockouts.find(userId).orElse(null);
    }

    /// 账号被删除时连同锁定行一起清掉。
    public void forget(String userId) {
        this.lockouts.deleteAll(userId);
    }

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    private boolean isLockActive(LockoutState state, Instant now) {
        return !this.properties.isLockoutAutoRelease() || state.lockedUntil().isAfter(now);
    }
}