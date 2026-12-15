package dev.axiom.fixtures.reconcile;

/** A Jupiter class whose base class has a JUnit 4 test: its own Jupiter test fails. */
public class JupiterOnJunit4BaseFixture extends Junit4BaseFixture {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void sub(int n) {
        throw new AssertionError("row " + n + " fails");
    }
}
