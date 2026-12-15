package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/** A Jupiter class that is disabled as a whole: its tests are discovered and none of them runs. */
@Disabled("on purpose")
public class DisabledJupiterClassFixture {

    @Test
    void one() {
        fail("a disabled class must not run");
    }

    @Test
    void two() {
        fail("a disabled class must not run");
    }
}
