package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.config.GcProperties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LazyRetentionScannerTest {

    private final PolicySpecV1 parser = new PolicySpecV1(new ObjectMapper());

    private static String policy(String window) {
        return "{\"v\":1,\"retention\":{\"window\":\"" + window + "\",\"min_age\":1000000,"
                + "\"top\":1,\"rank\":\"age\",\"expire_checkpoint\":false,\"rescan_reclaimed\":false}}";
    }

    @Test
    void scansWhenWindowShorterThanCronAndDue() {
        RetentionScanCoordinator coordinator = mock(RetentionScanCoordinator.class);
        RetentionScanStateStore store = mock(RetentionScanStateStore.class);
        when(store.lastScannedAt(anyString(), anyString())).thenReturn(Optional.empty());
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("5min")), parser, coordinator, store, new GcProperties());
        scanner.maybeScan("u", "c");
        verify(coordinator).scanCid(eq("u"), eq("c"), any(CidPolicy.class), any(Instant.class));
    }

    @Test
    void doesNotScanWhenRecentlyScanned() {
        RetentionScanCoordinator coordinator = mock(RetentionScanCoordinator.class);
        RetentionScanStateStore store = mock(RetentionScanStateStore.class);
        when(store.lastScannedAt(anyString(), anyString())).thenReturn(Optional.of(Instant.now()));
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("5min")), parser, coordinator, store, new GcProperties());
        scanner.maybeScan("u", "c");
        verifyNoInteractions(coordinator);
    }

    @Test
    void doesNotScanWhenWindowNotShorterThanCronPeriod() {
        RetentionScanCoordinator coordinator = mock(RetentionScanCoordinator.class);
        RetentionScanStateStore store = mock(RetentionScanStateStore.class);
        when(store.lastScannedAt(anyString(), anyString())).thenReturn(Optional.empty());
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("2h")), parser, coordinator, store, new GcProperties());
        scanner.maybeScan("u", "c");
        verifyNoInteractions(coordinator);
    }

    @Test
    void ignoresMissingPolicy() {
        RetentionScanCoordinator coordinator = mock(RetentionScanCoordinator.class);
        RetentionScanStateStore store = mock(RetentionScanStateStore.class);
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(null), parser, coordinator, store, new GcProperties());
        assertDoesNotThrow(() -> scanner.maybeScan("u", "c"));
        verifyNoInteractions(coordinator);
    }

    private record FakeSource(String json) implements CidPolicySource {
        @Override
        public List<CidPolicyEntry> all() {
            return List.of();
        }

        @Override
        public Optional<String> policyJson(String userId, String cid) {
            return Optional.ofNullable(json);
        }
    }
}
