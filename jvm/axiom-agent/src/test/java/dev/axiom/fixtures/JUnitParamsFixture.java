package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;

import junitparams.JUnitParamsRunner;
import junitparams.Parameters;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) whose test names
 * contain commas and whose descriptions carry a unique id that differs from the display name.
 */
@RunWith(JUnitParamsRunner.class)
public class JUnitParamsFixture {

    @Test
    @Parameters({"1, 2, 3", "2, 3, 5"})
    public void adds(int a, int b, int sum) {
        assertEquals(sum, a + b);
    }

    @Test
    @Parameters({"1, 1, 2", "2, 2, 5"})
    public void addsWithOneWrongRow(int a, int b, int sum) {
        assertEquals(sum, a + b);
    }

    @Test
    public void plain() {
        assertEquals(2, 1 + 1);
    }
}
