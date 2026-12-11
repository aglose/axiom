package dev.axiom.fixtures;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) that the runner takes
 * for an ArchUnit class: the ArchUnit package name is in its constant pool, as it is in every
 * class that uses ArchUnit. It does not use ArchUnit, so the tests need no ArchUnit jar.
 */
public class ArchUnitMarkedFixture {

    /** A constant stays in the constant pool of the class that declares it. */
    public static final String MARKER = "com/tngtech/archunit/Fake";

    @Test
    public void layersAreRespected() {
        assertEquals(25, MARKER.length());
    }

    @Test
    public void noCycles() {
        assertEquals('c', MARKER.charAt(0));
    }
}
