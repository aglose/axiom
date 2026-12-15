package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** An assumption in {@code @BeforeAll} that does not hold: nothing of the class runs, and nothing fails. */
public class BeforeAllAbortsFixture {

    @BeforeAll
    static void onlyOnSomeMachines() {
        assumeTrue(false, "not on this machine");
    }

    @Test
    void first() {}

    @Test
    void second() {}
}
