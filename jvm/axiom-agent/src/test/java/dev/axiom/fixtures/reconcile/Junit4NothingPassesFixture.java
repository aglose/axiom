package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import org.junit.Ignore;
import org.junit.Test;

/** No test of this JUnit 4 class passes: one is ignored, one stops on an assumption. */
public class Junit4NothingPassesFixture {

    @Ignore("not now")
    @Test
    public void ignored() {}

    @Test
    public void assumes() {
        assumeTrue(false);
    }
}
