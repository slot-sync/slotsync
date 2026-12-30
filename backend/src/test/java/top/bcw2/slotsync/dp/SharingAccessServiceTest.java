package top.bcw2.slotsync.dp;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;

import top.bcw2.slotsync.cp.sharing.ShareRepository;
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SharingAccessServiceTest {
    private final ShareRepository shares = mock(ShareRepository.class);
    private final CidChecker cids = mock(CidChecker.class);
    private final SharingAccessService access = new SharingAccessService(this.shares, this.cids);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void ownerRetainsWholeCidAccessWithoutAShare() {
        when(this.cids.exists("owner", "team")).thenReturn(true);
        var result = this.access.find("owner", "cli", null, "team", "private/a", Permission.DELETE);
        assertThat(result).isPresent();
        assertThat(result.get().shared()).isFalse();
        assertThat(result.get().sidPrefixes()).containsExactly("");
    }

    @Test
    void prefixGrantLimitsBothDirectReadsAndListResults() {
        when(this.shares.access("reader", "cli", "team", Permission.READ))
                .thenReturn(List.of(new ShareRepository.AccessGrant("owner", "", "public/", true, false, false)));
        assertThat(this.access.find("reader", "cli", null, "team", "public/a", Permission.READ))
                .map(SharingAccessService.Access::ownerId).contains("owner");
        assertThat(this.access.find("reader", "cli", null, "team", "private/a", Permission.READ)).isEmpty();
        var list = this.access.find("reader", "cli", null, "team", null, Permission.READ).orElseThrow();
        assertThat(list.sidPrefixes()).containsExactly("public/");
        assertThat(list.allows("public/a")).isTrue();
        assertThat(list.allows("private/a")).isFalse();
    }

    @Test
    void revocationIsObservedOnTheNextLookup() {
        when(this.shares.access("reader", "cli", "team", Permission.WRITE))
                .thenReturn(List.of(new ShareRepository.AccessGrant("owner", "", "", true, true, false)))
                .thenReturn(List.of());
        assertThat(this.access.find("reader", "cli", null, "team", "a", Permission.WRITE)).isPresent();
        assertThat(this.access.find("reader", "cli", null, "team", "a", Permission.WRITE)).isEmpty();
    }

    @Test
    void sameCidFromTwoOwnersRequiresAnOwnerHint() {
        when(this.shares.access("reader", "cli", "team", Permission.READ)).thenReturn(List.of(
                new ShareRepository.AccessGrant("owner-a", "", "", true, false, false),
                new ShareRepository.AccessGrant("owner-b", "", "", true, false, false)));
        assertThatThrownBy(() -> this.access.find("reader", "cli", null, "team", "a", Permission.READ))
                .isInstanceOf(AmbiguousShareException.class);
        assertThat(this.access.find("reader", "cli", "owner-b", "team", "a", Permission.READ))
                .map(SharingAccessService.Access::ownerId).contains("owner-b");
    }

    @Test
    void readGrantDoesNotImplyWriteOrDelete() {
        when(this.shares.access("reader", "cli", "team", Permission.WRITE)).thenReturn(List.of());
        when(this.shares.access("reader", "cli", "team", Permission.DELETE)).thenReturn(List.of());
        assertThat(this.access.find("reader", "cli", null, "team", "a", Permission.WRITE)).isEmpty();
        assertThat(this.access.find("reader", "cli", null, "team", "a", Permission.DELETE)).isEmpty();
    }
}
