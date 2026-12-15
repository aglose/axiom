package dev.axiom.fixtures.reconcile;

/** A class half migrated where both tests pass. */
public class MixedEnginesPassFixture {

    @org.junit.Test
    public void legacy() {}

    @org.junit.jupiter.api.Test
    void modern() {}
}
