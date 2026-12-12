package top.bcw2.slotsync.storage;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SlotMetaTest {

    @Test
    void formatsUpdatedAtAsIsoUtcTruncatedToSeconds() {
        SlotMeta meta = SlotMeta.of("s1", new VersionRef(3L, 7L), 42L,
                Instant.parse("2026-12-08T09:03:52.987Z"));
        assertEquals("s1", meta.sid());
        assertEquals(7L, meta.version());
        assertEquals(3L, meta.incarnation());
        assertEquals(42L, meta.size());
        assertEquals("2026-12-08T09:03:52Z", meta.updated_at());
    }
}
