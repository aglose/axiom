package dev.axiom.fixtures.reconcile;

/** A JUnit 4 class with a Jupiter-annotated method that Jupiter does not run (it is private). */
public class HiddenJupiterInJunit4Fixture {

    @org.junit.Test
    public void legacy() {}

    @org.junit.jupiter.api.Test
    private void hidden() {}
}
