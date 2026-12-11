package dev.axiom.fixtures;

import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) whose test ends the
 * JVM it runs in, as a test that calls {@code System.exit} does: its worker dies every time.
 */
public class V034ExitingFixture {

    @Test
    public void exitsTheJvm() {
        System.exit(7);
    }
}
