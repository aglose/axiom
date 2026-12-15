package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A test that fails, followed by an @AfterEach whose assumption does not hold: the test still failed. */
public class AfterEachAbortsFixture {

    @AfterEach
    void cleanup() {
        assumeTrue(false, "cleanup not on this machine");
    }

    @Test
    void fails() {
        fail("the real failure");
    }
}
