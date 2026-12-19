package top.bcw2.slotsync.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WritePreconditionTest {

    private static final VersionRef CURRENT = new VersionRef(2, 3);

    @Test
    void noHeadersSatisfyEverything() {
        WritePrecondition precondition = WritePrecondition.fromHeaders(null, null);

        assertTrue(precondition.isSatisfiedBy(null));
        assertTrue(precondition.isSatisfiedBy(CURRENT));
        assertTrue(WritePrecondition.NONE.isSatisfiedBy(CURRENT));
    }

    @Test
    void ifMatchStarRequiresAnExistingSlot() {
        WritePrecondition precondition = WritePrecondition.fromHeaders("*", null);

        assertFalse(precondition.isSatisfiedBy(null));
        assertTrue(precondition.isSatisfiedBy(CURRENT));
    }

    @Test
    void ifMatchTagRequiresExactIncarnationAndVersion() {
        WritePrecondition precondition = WritePrecondition.fromHeaders("\"2:3\"", null);

        assertFalse(precondition.isSatisfiedBy(null));
        assertTrue(precondition.isSatisfiedBy(CURRENT));
        assertFalse(precondition.isSatisfiedBy(new VersionRef(1, 3)));
        assertFalse(precondition.isSatisfiedBy(new VersionRef(2, 2)));
    }

    @Test
    void ifNoneMatchStarRequiresAbsence() {
        WritePrecondition precondition = WritePrecondition.fromHeaders(null, "*");

        assertTrue(precondition.isSatisfiedBy(null));
        assertFalse(precondition.isSatisfiedBy(CURRENT));
    }

    @Test
    void ifNoneMatchTagRejectsOnlyAnExactMatch() {
        WritePrecondition precondition = WritePrecondition.fromHeaders(null, "\"2:3\"");

        assertTrue(precondition.isSatisfiedBy(null));
        assertFalse(precondition.isSatisfiedBy(CURRENT));
        assertTrue(precondition.isSatisfiedBy(new VersionRef(1, 3)));
        assertTrue(precondition.isSatisfiedBy(new VersionRef(2, 4)));
    }

    @Test
    void bothHeadersMustHold() {
        assertTrue(WritePrecondition.fromHeaders("\"2:3\"", "\"9:9\"").isSatisfiedBy(CURRENT));
        assertFalse(WritePrecondition.fromHeaders("\"2:3\"", "\"2:3\"").isSatisfiedBy(CURRENT));
        assertFalse(WritePrecondition.fromHeaders("\"1:1\"", "\"9:9\"").isSatisfiedBy(CURRENT));
    }

    @Test
    void listsAndWildcardsAreAccepted() {
        WritePrecondition match = WritePrecondition.fromHeaders("\"1:1\", \"2:3\"", null);
        WritePrecondition none = WritePrecondition.fromHeaders(null, "\"1:1\", \"8:8\"");

        assertTrue(match.isSatisfiedBy(CURRENT));
        assertTrue(none.isSatisfiedBy(CURRENT));
        assertTrue(WritePrecondition.fromHeaders("*", null).isSatisfiedBy(CURRENT));
    }

    @Test
    void weakValidatorsAreRejectedForBothHeaders() {
        IllegalArgumentException match = assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders("W/\"2:3\"", null));
        IllegalArgumentException noneMatch = assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders(null, "\"2:3\", W/\"2:4\""));

        assertTrue(match.getMessage().contains("weak"));
        assertTrue(noneMatch.getMessage().contains("weak"));
    }

    @Test
    void malformedTagsAndBlankElementsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders("not-a-tag", null));
        assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders(null, "not-a-tag"));
        assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders("\"2:3\", , \"2:4\"", null));
        assertThrows(IllegalArgumentException.class,
                () -> WritePrecondition.fromHeaders("", null));
    }
}
