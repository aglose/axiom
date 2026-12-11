package dev.axiom.fixtures;

import java.lang.ref.WeakReference;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Jupiter fixture that tells {@code WarmPoolLoaderTest} which class loader ran it. This build's
 * own test task finds it too; there it has nobody to report to and passes.
 */
class LoaderProbeJupiterFixture {

    @Test
    void reportsItsLoader() {
        @SuppressWarnings("unchecked")
        List<Object> seen = (List<Object>) System.getProperties().get(LoaderProbeJunit4Fixture.SEEN_LOADERS);
        if (seen != null) seen.add(new WeakReference<>(getClass().getClassLoader()));
    }
}
