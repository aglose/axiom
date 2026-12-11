package dev.axiom.fixtures;

import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) with a test that
 * fails wherever and with whatever it runs: a real failure.
 */
public class V034AlwaysFailsFixture {

    @Test
    public void isBroken() {
        fail("broken on purpose");
    }

    @Test
    public void passes() {}
}
