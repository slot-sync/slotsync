package top.bcw2.slotsync.policy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
// import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicySpecV1Test {

    private final PolicySpecV1 parser = new PolicySpecV1(new ObjectMapper());

    private static String policy(String window, long minAge, int top, String rank,
            boolean expireCheckpoint, boolean rescanReclaimed) {
        return """
                {"v":1,"retention":{"window":"%s","min_age":%d,"top":%d,"rank":"%s","expire_checkpoint":%b,"rescan_reclaimed":%b}}
                """.formatted(window, minAge, top, rank, expireCheckpoint, rescanReclaimed);
    }

    @Test
    void parsesValidPolicy() {
        CidPolicy policy = parser.parse(policy("1w", 14_400_000_000L, 5, "age", false, false));
        assertEquals(1, policy.v());
        RetentionPolicy r = policy.retention();
        assertEquals(new Window(1, Window.Unit.WEEK), r.window());
        assertEquals(14_400_000_000L, r.minAgeMicros());
        assertEquals(5, r.top());
        assertEquals(RetentionPolicy.Rank.AGE, r.rank());
        assertFalse(r.expireCheckpoint());
        assertFalse(r.rescanReclaimed());
    }

    @Test
    void parsesCalendarDurationUnits() {
        assertEquals(new Window(1, Window.Unit.MONTH), parser.parse(policy("1mon", 1, 1, "age", false, false)).retention().window());
        assertEquals(new Window(2, Window.Unit.YEAR), parser.parse(policy("2y", 1, 1, "recency", true, true)).retention().window());
        assertEquals(new Window(4, Window.Unit.HOUR), parser.parse(policy("4h", 1, 1, "age", false, false)).retention().window());
    }

    @Test
    void rejectsUnknownVersion() {
        assertThrows(PolicyValidationException.class,
                () -> parser.parse("{\"v\":2,\"retention\":{\"window\":\"1w\",\"min_age\":1,\"top\":1,\"rank\":\"age\",\"expire_checkpoint\":false,\"rescan_reclaimed\":false}}"));
    }

    @Test
    void rejectsMissingField() {
        assertThrows(PolicyValidationException.class,
                () -> parser.parse("{\"v\":1,\"retention\":{\"window\":\"1w\",\"min_age\":1,\"top\":1,\"rank\":\"age\",\"expire_checkpoint\":false}}"));
    }

    @Test
    void rejectsBadDuration() {
        assertThrows(PolicyValidationException.class, () -> parser.parse(policy("1x", 1, 1, "age", false, false)));
        assertThrows(PolicyValidationException.class, () -> parser.parse(policy("0w", 1, 1, "age", false, false)));
        assertThrows(PolicyValidationException.class, () -> parser.parse(policy("w", 1, 1, "age", false, false)));
    }

    @Test
    void rejectsBadRank() {
        assertThrows(PolicyValidationException.class, () -> parser.parse(policy("1w", 1, 1, "newest", false, false)));
    }

    @Test
    void rejectsInvalidJson() {
        assertThrows(PolicyValidationException.class, () -> parser.parse("{not json"));
    }
}
