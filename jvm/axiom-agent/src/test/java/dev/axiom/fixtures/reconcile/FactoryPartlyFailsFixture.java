package dev.axiom.fixtures.reconcile;

import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** The only test of the class is a factory that makes one passing test and then fails. */
public class FactoryPartlyFailsFixture {

    @TestFactory
    Stream<DynamicTest> f() {
        return Stream.concat(
                Stream.of(dynamicTest("ok", () -> {})),
                Stream.<DynamicTest>generate(() -> {
                    throw new IllegalStateException("the factory fails while streaming");
                }).limit(1));
    }
}
