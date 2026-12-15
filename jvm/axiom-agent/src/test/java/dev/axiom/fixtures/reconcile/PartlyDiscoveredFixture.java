package dev.axiom.fixtures.reconcile;

/**
 * Jupiter fixture with a method that exists but is no test (its {@code @Test} was removed after
 * the ids were recorded). The JUnit Platform discovers nothing for it.
 */
public class PartlyDiscoveredFixture {

    @org.junit.jupiter.api.Test
    void first() {}

    @org.junit.jupiter.api.Test
    void second() {}

    void wasATest() {}
}
