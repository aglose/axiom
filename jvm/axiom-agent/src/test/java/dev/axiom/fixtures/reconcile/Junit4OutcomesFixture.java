package dev.axiom.fixtures.reconcile;

import org.junit.Assume;
import org.junit.Ignore;
import org.junit.Test;

/** JUnit 4 fixture with a passing, an ignored and an assumption-stopped test. */
public class Junit4OutcomesFixture {

    @Test
    public void passes() {}

    @Test
    @Ignore("on purpose")
    public void ignored() {
        throw new AssertionError("an ignored test must not run");
    }

    @Test
    public void assumes() {
        Assume.assumeTrue(false);
    }
}
