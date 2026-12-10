package dev.axiom.fixtures;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collection;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) whose parameterized
 * test names contain an identity hash code, so they differ from one JVM to the next.
 */
@RunWith(Parameterized.class)
public class UnstableNameFixture {

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> data() {
        return Arrays.asList(new Object[][] {{new Object(), true}, {new Object(), false}});
    }

    private final Object value;
    private final boolean ok;

    public UnstableNameFixture(Object value, boolean ok) {
        this.value = value;
        this.ok = ok;
    }

    @Test
    public void holdsAValue() {
        assertNotNull(value);
    }

    @Test
    public void failsForTheSecondRow() {
        assertTrue(ok);
    }
}
