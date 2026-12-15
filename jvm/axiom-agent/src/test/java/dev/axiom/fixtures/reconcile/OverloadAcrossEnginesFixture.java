package dev.axiom.fixtures.reconcile;

import org.junit.jupiter.api.TestInfo;

/** One name, two tests: a JUnit 4 test that fails and a Jupiter test that passes. */
public class OverloadAcrossEnginesFixture {

    @org.junit.Test
    public void foo() {
        throw new AssertionError("the JUnit 4 foo fails");
    }

    @org.junit.jupiter.api.Test
    void foo(TestInfo info) {}
}
