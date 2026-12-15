package dev.axiom.fixtures.reconcile;

/** A class half migrated: a JUnit 4 test that passes and a Jupiter test that fails. */
public class MixedEnginesFixture {

    @org.junit.Test
    public void legacy() {}

    @org.junit.jupiter.api.Test
    void modern() {
        throw new AssertionError("the Jupiter test fails");
    }
}
