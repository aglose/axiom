package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.stream.Stream;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Jupiter fixture with one test of every outcome the runner must tell apart. It fails on
 * purpose, so this build's own test task leaves the package out.
 */
public class JupiterOutcomesFixture {

    @Test
    void passes() {}

    @Test
    @Disabled("on purpose")
    void disabled() {
        fail("a disabled test must not run");
    }

    @Test
    void aborts() {
        assumeTrue(false, "an assumption that does not hold");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void parameterized(int value) {
        if (value < 1) fail("never");
    }

    @TestFactory
    Stream<DynamicTest> factory() {
        return Stream.of(DynamicTest.dynamicTest("one", () -> {}), DynamicTest.dynamicTest("two", () -> {}));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @Disabled("on purpose")
    void disabledParameterized(int value) {
        fail("a disabled template must not run");
    }

    @TestFactory
    Stream<DynamicTest> emptyFactory() {
        return Stream.empty();
    }

    @Test
    void fails() {
        fail("fails on purpose");
    }
}
