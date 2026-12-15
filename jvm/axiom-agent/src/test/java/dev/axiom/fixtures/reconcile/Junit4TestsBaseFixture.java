package dev.axiom.fixtures.reconcile;

import org.junit.Ignore;
import org.junit.Test;

/** JUnit 4 tests that a subclass overrides without annotations of its own. */
public abstract class Junit4TestsBaseFixture {

    @Test
    public void foo() {}

    @Ignore("not now")
    @Test
    public void bar() {}
}
