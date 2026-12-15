package dev.axiom.fixtures.reconcile;

import org.junit.Ignore;
import org.junit.Test;

/** A JUnit 4 class ignored as a whole. */
@Ignore("on purpose")
public class IgnoredJunit4ClassFixture {

    @Test
    public void one() {
        throw new AssertionError("an ignored class must not run");
    }
}
