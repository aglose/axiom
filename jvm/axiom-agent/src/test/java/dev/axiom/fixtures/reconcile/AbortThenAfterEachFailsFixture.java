package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A test stopped by an assumption whose @AfterEach then fails: the test failed. */
public class AbortThenAfterEachFailsFixture {

    @AfterEach
    void cleanup() {
        fail("cleanup broke");
    }

    @Test
    void aborts() {
        assumeTrue(false, "not on this machine");
    }
}
