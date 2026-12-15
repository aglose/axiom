package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;

/** Enclosed classes: one passes, the other is stopped by an assumption in @BeforeClass. */
@RunWith(Enclosed.class)
public class EnclosedStoppedFixture {

    public static class A {
        @Test
        public void a() {}
    }

    public static class B {
        @BeforeClass
        public static void onlyOnSomeMachines() {
            assumeTrue(false);
        }

        @Test
        public void b() {
            throw new AssertionError("never runs");
        }
    }
}
