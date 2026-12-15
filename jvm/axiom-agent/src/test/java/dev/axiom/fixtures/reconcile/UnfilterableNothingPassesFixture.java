package dev.axiom.fixtures.reconcile;

import static org.junit.Assume.assumeTrue;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;

/** On a runner that cannot be filtered, no test passes: one is ignored, one stops on an assumption. */
@RunWith(UnfilterableRunner.class)
public class UnfilterableNothingPassesFixture {

    @Ignore("not now")
    @Test
    public void ignored() {}

    @Test
    public void assumes() {
        assumeTrue(false);
    }
}
