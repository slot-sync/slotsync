package top.bcw2.slotsync.cp.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.admin.AdminService;
import top.bcw2.slotsync.cp.client.ClientRepository;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;
import top.bcw2.slotsync.cp.security.LockoutService;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;

/// 首个注册用户成为管理员（issue #36）：认领、插入、记录管理员在同一事务里。
class AccountServiceRegistrationTest {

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
        when(this.passwordEncoder.encode(anyString())).thenReturn("hash");
        when(this.tx.execute(any())).thenAnswer(invocation -> {
            org.springframework.transaction.support.TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });
    }

    @Test
    void firstSuccessfulRegistrationOnAFreshInstanceBecomesAdmin() {
        when(this.users.claimFirstRegistration()).thenReturn(1);

        UserAccount account = this.service.register("Alice@Example.com", "correct horse battery");

        assertThat(account.isAdmin()).isTrue();
        ArgumentCaptor<UserAccount> inserted = ArgumentCaptor.forClass(UserAccount.class);
        verify(this.users).insert(inserted.capture());
        assertThat(inserted.getValue().isAdmin()).isTrue();
        verify(this.users).recordFirstAdmin(account.id());
    }

    @Test
    void laterRegistrationsAreOrdinaryUsers() {
        when(this.users.claimFirstRegistration()).thenReturn(0);

        UserAccount account = this.service.register("bob@example.com", "correct horse battery");

        assertThat(account.isAdmin()).isFalse();
        ArgumentCaptor<UserAccount> inserted = ArgumentCaptor.forClass(UserAccount.class);
        verify(this.users).insert(inserted.capture());
        assertThat(inserted.getValue().isAdmin()).isFalse();
        verify(this.users, never()).recordFirstAdmin(any());
    }

    @Test
    void aFailedFirstRegistrationDoesNotRecordAnAdmin() {
        when(this.users.claimFirstRegistration()).thenReturn(1);
        org.mockito.Mockito.doThrow(new DuplicateKeyException("duplicate email"))
                .when(this.users).insert(any());

        assertThatThrownBy(() -> this.service.register("alice@example.com", "correct horse battery"))
                .isInstanceOf(ApiException.class)
                .hasMessage("email already registered");

        verify(this.users, never()).recordFirstAdmin(any());
    }

    @Test
    void passwordLoginGrantsAdminAuthorityOnlyToAdminAccount() {
        UserAccount admin = new UserAccount("admin-id", "admin@example.com", "hash", Instant.now(),
                true, null, UserAccount.TotpState.none(), true);
        UserAccount member = new UserAccount("member-id", "member@example.com", "hash", Instant.now());
        when(this.users.findByNormalizedEmail("admin@example.com")).thenReturn(Optional.of(admin));
        when(this.users.findByNormalizedEmail("member@example.com")).thenReturn(Optional.of(member));
        when(this.passwordEncoder.matches("right password", "hash")).thenReturn(true);

        Authentication adminAuth = this.service.authenticate("admin@example.com", "right password", null);
        Authentication memberAuth = this.service.authenticate("member@example.com", "right password", null);

        assertThat(adminAuth.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .contains("ROLE_USER", "ROLE_ADMIN");
        assertThat(memberAuth.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_USER");
    }

    @Test
    void passkeyLoginAlsoGrantsAdminAuthorityFromTheStoredAccount() {
        UserAccount admin = new UserAccount("admin-id", "admin@example.com", "hash", Instant.now(),
                true, null, UserAccount.TotpState.none(), true);
        when(this.users.findById("admin-id")).thenReturn(Optional.of(admin));

        Authentication auth = this.service.authenticatePasskey("admin-id");

        assertThat(auth.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                .contains("ROLE_USER", "ROLE_ADMIN");
    }
}
