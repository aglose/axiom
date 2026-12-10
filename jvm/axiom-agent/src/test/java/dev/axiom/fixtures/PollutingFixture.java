package dev.axiom.fixtures;

import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) that leaves state
 * behind in its JVM, the way a leaked static or an unfinished Mockito stubbing does.
 */
public class PollutingFixture {

    @Test
    public void leavesStateBehind() {
        System.setProperty("axiom.fixture.polluted", "true");
    }
}
