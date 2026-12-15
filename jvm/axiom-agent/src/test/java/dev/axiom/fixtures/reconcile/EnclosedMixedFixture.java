package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.experimental.runners.Enclosed;
import org.junit.runner.RunWith;

/** Enclosed classes: one is stopped by an assumption in @BeforeClass, the others pass. */
@RunWith(Enclosed.class)
public class EnclosedMixedFixture {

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
        public void b() {}
    }

    public static class C {
        @Test
        public void c() {}
    }
}
