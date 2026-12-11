package top.bcw2.slotsync.cp.account;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/// 框架 formLogin 的账号来源。
///
/// `/login` 表单提交的 username 是邮箱；认证成功后 principal name 为 user_id，
/// 与 JSON 登录、OAuth token 的 principal_name 保持一致。
@Service
public class AccountUserDetailsService implements UserDetailsService {

    private final UserRepository users;

    public AccountUserDetailsService(UserRepository users) {
        this.users = users;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        String normalized;
        try {
            normalized = Emails.normalize(username);
        } catch (RuntimeException ex) {
            throw new UsernameNotFoundException("invalid email");
        }
        return this.users.findByNormalizedEmail(normalized)
                .map(account -> User.withUsername(account.id())
                        .password(account.passwordHash())
                        .roles("USER")
                        .build())
                .orElseThrow(() -> new UsernameNotFoundException("account not found"));
    }
}