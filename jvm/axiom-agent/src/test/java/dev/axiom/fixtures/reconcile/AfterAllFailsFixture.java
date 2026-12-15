package dev.axiom.fixtures.reconcile;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/** Every test passes and the class fails afterwards: Gradle fails the task, so must Axiom. */
public class AfterAllFailsFixture {

    @Test
    void passes() {}

    @AfterAll
    static void cleanUpFails() {
        throw new IllegalStateException("@AfterAll fails on purpose");
    }
}
