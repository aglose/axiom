package dev.axiom.fixtures.reconcile;

import org.junit.jupiter.api.Test;

/** A test interface: its default {@code @Test} methods run in every class that implements it. */
public interface ContractTests {

    @Test
    default void contractHolds() {}
}
