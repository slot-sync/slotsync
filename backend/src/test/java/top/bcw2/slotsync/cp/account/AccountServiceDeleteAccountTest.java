package top.bcw2.slotsync.cp.account;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.admin.AdminService;
import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;
import top.bcw2.slotsync.cp.security.LockoutService;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;

class AccountServiceDeleteAccountTest {

    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final TokenRepository tokens = mock(TokenRepository.class);
    private final ClientRepository clients = mock(ClientRepository.class);
    private final SessionService sessions = mock(SessionService.class);
    private final LockoutService lockouts = mock(LockoutService.class);
    private final TotpService totp = mock(TotpService.class);
    private final EmailVerificationService emails = mock(EmailVerificationService.class);
    private final AccountTokenRepository accountTokens = mock(AccountTokenRepository.class);
    private final AdminService admins = mock(AdminService.class);

    private AccountService service;

    @BeforeEach
    void setUp() {
        this.service = new AccountService(this.users, this.passwordEncoder, this.tx, this.tokens, this.clients,
                this.sessions, this.lockouts, this.totp, this.emails, this.accountTokens,
                new AuthHardeningProperties(), this.admins);
        doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(null);
            return null;
        }).when(this.tx).executeWithoutResult(any());
        when(this.users.findById("u1"))
                .thenReturn(Optional.of(new UserAccount("u1", "a@b.c", "hash", Instant.now())));
        when(this.passwordEncoder.matches("right", "hash")).thenReturn(true);
    }

    @Test
    void deletionClearsAuthorizationsConsentsAndClientNamespaces() {
        this.service.deleteAccount("u1", "right");

        verify(this.users).deleteById("u1");
        verify(this.tokens).deleteAll("u1");
        verify(this.tokens).deleteConsents("u1");
        verify(this.clients).deleteAll("u1");
        verify(this.sessions).revokeAll("u1");
        // 一次性令牌与锁定状态一并清掉：账号没了，验证/重置链接和失败计数也不该留着。
        verify(this.accountTokens).deleteAll("u1");
        verify(this.lockouts).forget("u1");
        verify(this.admins).ensureRemovalKeepsAdmin("u1");
        verify(this.admins).purgeUserQuota("u1");
    }

    @Test
    void aWrongPasswordChangesNothing() {
        assertThatThrownBy(() -> this.service.deleteAccount("u1", "wrong"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("password is incorrect");

        verify(this.users, never()).deleteById(any());
        verify(this.tokens, never()).deleteAll(any());
        verify(this.tokens, never()).deleteConsents(any());
        verify(this.clients, never()).deleteAll(any());
        verify(this.sessions, never()).revokeAll(any());
    }
}
