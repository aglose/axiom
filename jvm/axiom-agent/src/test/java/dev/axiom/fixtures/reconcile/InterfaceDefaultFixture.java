package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

/** Gets a passing test from {@link ContractTests} and has a failing one of its own. */
public class InterfaceDefaultFixture implements ContractTests {

    @Test
    void breaks() {
        fail("fails on purpose");
    }
}
