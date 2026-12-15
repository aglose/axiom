package dev.axiom.fixtures.reconcile;

/** A JUnit 4 test migrated to Jupiter under a new name, which fails; another JUnit 4 test passes. */
public class GoneInMixedFixture {

    @org.junit.Test
    public void legacy() {}

    @org.junit.jupiter.api.Test
    void renamedTo() {
        throw new AssertionError("the migrated test fails");
    }
}
