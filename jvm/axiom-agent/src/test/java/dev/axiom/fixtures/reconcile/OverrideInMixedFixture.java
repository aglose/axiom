package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

/** Overrides inherited JUnit 4 tests (one stops on an assumption, one stays ignored) next to a passing Jupiter test. */
public class OverrideInMixedFixture extends Junit4TestsBaseFixture {

    @Override
    public void foo() {
        assumeTrue(false);
    }

    @Override
    public void bar() {}

    @org.junit.jupiter.api.Test
    void modern() {}
}
