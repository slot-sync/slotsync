package top.bcw2.slotsync.policy;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class LazyRetentionScannerTest {

    private final PolicySpecV1 parser = new PolicySpecV1(new ObjectMapper());

    private static String policy(String window) {
        return "{\"v\":1,\"retention\":{\"window\":\"" + window + "\",\"min_age\":1000000,"
                + "\"top\":1,\"rank\":\"age\",\"expire_checkpoint\":false,\"rescan_reclaimed\":false}}";
    }

    @Test
    void scansWhenWindowShorterThanCronPeriod() {
        RetentionEngine engine = mock(RetentionEngine.class);
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("5min")), parser, engine, 3_600_000);
        scanner.maybeScan("u", "c");
        verify(engine).scanCid(eq("u"), eq("c"), any(CidPolicy.class), any(Instant.class));
    }

    @Test
    void doesNotScanWhenWindowNotShorterThanCronPeriod() {
        RetentionEngine engine = mock(RetentionEngine.class);
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("2h")), parser, engine, 3_600_000);
        scanner.maybeScan("u", "c");
        verifyNoInteractions(engine);
    }

    @Test
    void throttlesToOncePerWindow() {
        RetentionEngine engine = mock(RetentionEngine.class);
        LazyRetentionScanner scanner = new LazyRetentionScanner(
                new FakeSource(policy("5min")), parser, engine, 3_600_000);
        scanner.maybeScan("u", "c");
        scanner.maybeScan("u", "c");
        verify(engine, times(1)).scanCid(eq("u"), eq("c"), any(CidPolicy.class), any(Instant.class));
    }

    @Test
    void ignoresMissingPolicy() {
        RetentionEngine engine = mock(RetentionEngine.class);
        LazyRetentionScanner scanner = new LazyRetentionScanner(new FakeSource(null), parser, engine, 3_600_000);
        assertDoesNotThrow(() -> scanner.maybeScan("u", "c"));
        verifyNoInteractions(engine);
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
