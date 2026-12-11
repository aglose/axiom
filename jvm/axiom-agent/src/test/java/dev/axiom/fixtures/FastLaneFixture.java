package dev.axiom.fixtures;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** JUnit 4 fixture (never run by this build's own Jupiter-only test task): an ordinary, quick class. */
public class FastLaneFixture {

    @Test
    public void first() {
        assertTrue(true);
    }

    @Test
    public void second() {
        assertTrue(Integer.parseInt("2") == 2);
    }
}
