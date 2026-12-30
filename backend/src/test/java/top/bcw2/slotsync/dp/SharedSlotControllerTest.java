package top.bcw2.slotsync.dp;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import top.bcw2.slotsync.common.ContentIntegrity;
import top.bcw2.slotsync.cp.sharing.ShareRepository;
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.policy.LazyRetentionScanner;
import top.bcw2.slotsync.storage.AttributedSlotStorage;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotValue;
import top.bcw2.slotsync.storage.VersionRef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SharedSlotControllerTest {
    private final AttributedSlotStorage storage = mock(AttributedSlotStorage.class);
    private final CidChecker cids = mock(CidChecker.class);
    private final SharingAccessService access = mock(SharingAccessService.class);
    private final ShareRepository shares = mock(ShareRepository.class);
    private final ChangeEventPublisher events = mock(ChangeEventPublisher.class);
    private SlotController controller;

    @BeforeEach
    void setUp() {
        QuotaProperties quota = new QuotaProperties();
        quota.setMaxObjectBytes(1024);
        DpListProperties list = new DpListProperties();
        list.setMaxSpan(100);
        this.controller = new SlotController(this.storage, this.cids, quota, list,
                mock(LazyRetentionScanner.class), this.events, this.access, this.shares);
    }

    private SharingAccessService.Access grant(Permission permission) {
        var value = new SharingAccessService.Access("owner", "writer", "cli", Set.of(""), true);
        when(this.access.find("team", "doc", permission)).thenReturn(Optional.of(value));
        return value;
    }

    @Test
    void sharedWriteUsesTheOwnerNamespaceButPersistsAndAuditsTheActualActor() {
        grant(Permission.WRITE);
        VersionRef version = new VersionRef(3, 7);
        when(this.storage.put(eq("owner"), eq("team"), eq("doc"), any(), any(), eq("writer"))).thenReturn(version);

        var response = this.controller.put("team", "doc", new byte[] {1}, null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(this.shares).audit("WRITE", "writer", "owner", "team", "writer", "cli", "doc", 7L, 3L);
        verify(this.events).upsert("owner", "team", "doc", version);
    }

    @Test
    void currentReadReturnsDigestAndActorMetadata() {
        grant(Permission.READ);
        byte[] hello = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(this.storage.get("owner", "team", "doc"))
                .thenReturn(new SlotValue(new VersionRef(3, 7), hello, "writer"));

        var response = this.controller.get("team", "doc", null, null);

        assertThat(response.getHeaders().getFirst("X-Slot-SHA256")).isEqualTo(ContentIntegrity.sha256(hello));
        assertThat(response.getHeaders().getFirst("X-Actor")).isEqualTo("writer");
    }

    @Test
    void readGrantDoesNotAllowWriteAndKeepsTheOriginalDenialShape() {
        when(this.access.find("team", "doc", Permission.WRITE)).thenReturn(Optional.empty());
        var response = this.controller.put("team", "doc", new byte[] {1}, null, null);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isInstanceOf(top.bcw2.slotsync.common.ApiError.class);
        assertThat(((top.bcw2.slotsync.common.ApiError) response.getBody()).error()).isEqualTo("cid_not_found");
        assertThat(((top.bcw2.slotsync.common.ApiError) response.getBody()).message())
                .isEqualTo("client namespace does not exist");
    }

    @Test
    void prefixOnlyListUsesFilteredStoragePagination() {
        var grant = new SharingAccessService.Access("owner", "reader", null, Set.of("public/"), true);
        when(this.access.find("team", null, Permission.READ)).thenReturn(Optional.of(grant));
        when(this.storage.list("owner", "team", 0, 20, Set.of("public/")))
                .thenReturn(new SlotPage(List.of(), 0));

        var response = this.controller.list("team", 0, 20);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(this.storage).list("owner", "team", 0, 20, Set.of("public/"));
    }
}
