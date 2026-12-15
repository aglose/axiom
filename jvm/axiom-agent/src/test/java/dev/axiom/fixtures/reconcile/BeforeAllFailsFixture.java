package dev.axiom.fixtures.reconcile;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The class fails before any test runs: the requested test never starts. */
public class BeforeAllFailsFixture {

    @BeforeAll
    static void setUpFails() {
        throw new IllegalStateException("@BeforeAll fails on purpose");
    }

    @Test
    void neverRuns() {}
}
