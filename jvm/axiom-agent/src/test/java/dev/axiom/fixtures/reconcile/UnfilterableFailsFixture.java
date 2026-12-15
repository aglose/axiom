package dev.axiom.fixtures.reconcile;

import org.junit.Test;
import org.junit.runner.RunWith;

/** On a runner that cannot be filtered, the only test fails. */
@RunWith(UnfilterableRunner.class)
public class UnfilterableFailsFixture {

    @Test
    public void renamedTo() {
        throw new AssertionError("the only test fails");
    }
}
