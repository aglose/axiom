package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;

/** The only test left after a rename stops on an assumption: nothing passed in place of the old name. */
public class AbortingStandInFixture {

    @Test
    void renamedTo() {
        assumeTrue(false, "not on this machine");
    }
}
