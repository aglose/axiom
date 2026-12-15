package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import org.junit.BeforeClass;
import org.junit.Test;

/** A JUnit 4 class stopped by an assumption in @BeforeClass. */
public class Junit4BeforeClassAssumeFixture {

    @BeforeClass
    public static void onlyOnSomeMachines() {
        assumeTrue(false);
    }

    @Test
    public void a() {}

    @Test
    public void c() {}
}
