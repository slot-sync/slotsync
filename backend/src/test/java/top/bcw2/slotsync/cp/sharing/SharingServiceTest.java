package top.bcw2.slotsync.cp.sharing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.account.UserAccount;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.cp.client.ClientRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SharingServiceTest {
    private final ShareRepository shares = mock(ShareRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ClientRepository clients = mock(ClientRepository.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private SharingService service;

    @BeforeEach
    void setUp() {
        this.service = new SharingService(this.shares, this.users, this.clients, this.tx);
        when(this.tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(invocation -> {
            java.util.function.Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(this.tx).executeWithoutResult(any());
        when(this.clients.exists("owner", "team")).thenReturn(true);
    }

    @Test
    void grantNormalizesWriteToIncludeReadAndAuditsTheDecision() {
        UserAccount grantee = new UserAccount("reader", "reader@example.com", "hash", Instant.now());
        when(this.users.findByNormalizedEmail("reader@example.com")).thenReturn(Optional.of(grantee));
        java.util.concurrent.atomic.AtomicReference<String> id = new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(invocation -> {
            id.set(invocation.getArgument(0));
            return null;
        }).when(this.shares).insert(any(), eq("owner"), eq("team"), eq("reader"), eq(""), eq("public/"),
                eq(true), eq(true), eq(false), any());
        when(this.shares.outgoing("owner", "team")).thenAnswer(invocation -> List.of(
                new ShareRepository.Share(id.get(), "owner", "owner@example.com", "team", "reader",
                        grantee.email(), "", "public/", true, true, false, "2026-01-01T00:00:00Z")));

        ShareRepository.Share result = this.service.grant("owner", "team",
                new SharingService.ShareInput("READER@example.com", null, "public/", false, true, false));

        assertThat(result.canRead()).isTrue();
        assertThat(result.canWrite()).isTrue();
        verify(this.shares).insert(any(), eq("owner"), eq("team"), eq("reader"), eq(""), eq("public/"),
                eq(true), eq(true), eq(false), any());
        verify(this.shares).audit(eq("GRANT"), eq("owner"), eq("owner"), eq("team"), eq("reader"),
                eq(null), eq("public/"), eq(null), eq(null));
    }

    @Test
    void revokeDeletesTheGrantAndWritesAnAuditEntry() {
        ShareRepository.Share stored = new ShareRepository.Share("share-1", "owner", "owner@example.com",
                "team", "reader", "reader@example.com", "cli", "", true, false, false, "now");
        when(this.shares.findOwned("share-1", "owner", "team")).thenReturn(Optional.of(stored));
        when(this.shares.delete("share-1", "owner", "team")).thenReturn(true);

        this.service.revoke("owner", "team", "share-1");

        verify(this.shares).audit("REVOKE", "owner", "owner", "team", "reader", "cli", null, null, null);
    }
}
