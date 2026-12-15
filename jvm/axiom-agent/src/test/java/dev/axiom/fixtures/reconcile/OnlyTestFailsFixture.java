package dev.axiom.fixtures.reconcile;

import org.junit.jupiter.api.Test;

/** The only test of the class fails; a request for it and for its old name: neither passes. */
public class OnlyTestFailsFixture {

    @Test
    void renamedTo() {
        throw new AssertionError("the only test fails");
    }
}
