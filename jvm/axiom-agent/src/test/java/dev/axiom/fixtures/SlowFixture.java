package dev.axiom.fixtures;

import org.junit.Test;

/** JUnit 4 fixture (never run by this build's own Jupiter-only test task): tests that take a while. */
public class SlowFixture {

    @Test
    public void first() throws Exception {
        Thread.sleep(400);
    }

    @Test
    public void second() throws Exception {
        Thread.sleep(400);
    }

    @Test
    public void third() throws Exception {
        Thread.sleep(400);
    }

    /** Same tests under other class names, so they can be spread over several workers. */
    public static class Two extends SlowFixture {}

    /** See {@link Two}. */
    public static class Three extends SlowFixture {}

    /** See {@link Two}. */
    public static class Four extends SlowFixture {}
}
