package dev.axiom.fixtures;

import java.lang.ref.WeakReference;
import java.util.List;
import org.junit.Test;

/**
 * JUnit 4 fixture (never run by this build's own Jupiter-only test task) that tells
 * {@code WarmPoolLoaderTest} which class loader ran it.
 */
public class LoaderProbeJunit4Fixture {

    /** A system property, because that is the one place every class loader of a JVM shares. */
    public static final String SEEN_LOADERS = "axiom.test.loaderProbe";

    @Test
    public void reportsItsLoader() {
        @SuppressWarnings("unchecked")
        List<Object> seen = (List<Object>) System.getProperties().get(SEEN_LOADERS);
        if (seen != null) seen.add(new WeakReference<>(getClass().getClassLoader()));
    }
}
