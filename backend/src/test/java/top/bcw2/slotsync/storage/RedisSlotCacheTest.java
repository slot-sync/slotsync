package top.bcw2.slotsync.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class RedisSlotCacheTest {

    @Test
    void keyEncodesEachPartWithBase64Url() {
        assertEquals("dp:slot:v2:ZGV2LXVzZXI:YzE:czE", RedisSlotCache.key("dev-user", "c1", "s1"));
    }

    @Test
    void keyIsCollisionFreeWhenPartsContainSeparators() {
        assertNotEquals(RedisSlotCache.key("u:v", "c", "s"), RedisSlotCache.key("u", "v:c", "s"));
    }
}
