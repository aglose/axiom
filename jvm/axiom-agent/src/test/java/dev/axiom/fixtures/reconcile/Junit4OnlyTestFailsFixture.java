package dev.axiom.fixtures.reconcile;

import org.junit.Test;

/** The only test of this JUnit 4 class fails. */
public class Junit4OnlyTestFailsFixture {

    @Test
    public void renamedTo() {
        throw new AssertionError("the only test fails");
    }
}
