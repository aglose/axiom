package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;

import junitparams.JUnitParamsRunner;
import junitparams.Parameters;
import junitparams.naming.TestCaseName;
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

    /** The display name has nothing in common with the Java method name. */
    @Test
    @Parameters({"1, 2, 3", "2, 3, 5"})
    @TestCaseName("sum of {0} and {1} is {2}")
    public void addsWithCustomName(int a, int b, int sum) {
        assertEquals(sum, a + b);
    }

    @Test
    @Parameters({"1, 1, 2", "2, 2, 5"})
    @TestCaseName("[{index}] {params} ({method})")
    public void oldDefaultNameFormat(int a, int b, int sum) {
        assertEquals(sum, a + b);
    }

    @Test
    public void plain() {
        assertEquals(2, 1 + 1);
    }
}
