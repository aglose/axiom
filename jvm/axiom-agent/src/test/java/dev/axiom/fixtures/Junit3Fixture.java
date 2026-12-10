package dev.axiom.fixtures;

import junit.framework.TestCase;

/** JUnit 3 fixture (never run by this build's own Jupiter-only test task): passes only if {@code setUp} ran. */
public class Junit3Fixture extends TestCase {
    private String state;

    @Override
    protected void setUp() {
        state = "ready";
    }

    public void testNeedsSetUp() {
        assertEquals("ready", state);
    }
}
