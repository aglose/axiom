package dev.axiom.fixtures;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) that fails only when
 * {@link PollutingFixture} ran before it in the same JVM. Its name sorts after the polluter's.
 */
public class VictimOfPollutionFixture {

    @Test
    public void needsACleanJvm() {
        assertNull("another class left state behind", System.getProperty("axiom.fixture.polluted"));
    }

    @Test
    public void alwaysPasses() {}

    @Test
    public void failsEvenAlone() {
        if (Boolean.getBoolean("fixture.really.broken")) fail("a real failure");
    }
}
