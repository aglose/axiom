package dev.axiom.fixtures.reconcile;

import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** A test factory that fails, next to a test that passes. */
public class FactoryThrowsFixture {

    @TestFactory
    Stream<DynamicTest> factory() {
        throw new IllegalStateException("factory fails");
    }

    @Test
    void other() {}
}
