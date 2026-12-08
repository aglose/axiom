package dev.axiom.dsl;

import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * JUnit 5 extension enforcing {@link UnitProof} hermeticity defaults: pins {@link TimeZone} to
 * UTC and {@link Locale} to {@code en_US}, restores them on teardown, and provides a deterministic
 * {@link AxiomClock} and seeded {@link Random}.
 */
public final class AxiomProofExtension implements BeforeEachCallback, AfterEachCallback {

    private static final ThreadLocal<TimeZone> PREV_TZ = new ThreadLocal<>();
    private static final ThreadLocal<Locale> PREV_LOCALE = new ThreadLocal<>();
    private static final ThreadLocal<AxiomClock> ACTIVE_CLOCK = new ThreadLocal<>();
    private static final ThreadLocal<Random> ACTIVE_RANDOM = new ThreadLocal<>();

    public static AxiomClock clock() {
        AxiomClock c = ACTIVE_CLOCK.get();
        if (c == null) throw new IllegalStateException("AxiomProofExtension is not active on this thread");
        return c;
    }

    public static Random random() {
        Random r = ACTIVE_RANDOM.get();
        if (r == null) throw new IllegalStateException("AxiomProofExtension is not active on this thread");
        return r;
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        UnitProof ann = context.getTestMethod()
                .map(m -> m.getAnnotation(UnitProof.class))
                .orElseGet(() -> context.getTestClass().map(c -> c.getAnnotation(UnitProof.class)).orElse(null));
        long epoch = ann != null ? ann.fixedEpochMs() : 1_700_000_000_000L;
        long seed = ann != null ? ann.seed() : 42L;

        PREV_TZ.set(TimeZone.getDefault());
        PREV_LOCALE.set(Locale.getDefault());
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Locale.setDefault(Locale.US);
        ACTIVE_CLOCK.set(new AxiomClock(epoch));
        ACTIVE_RANDOM.set(new Random(seed));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        TimeZone tz = PREV_TZ.get();
        if (tz != null) TimeZone.setDefault(tz);
        Locale loc = PREV_LOCALE.get();
        if (loc != null) Locale.setDefault(loc);
        PREV_TZ.remove();
        PREV_LOCALE.remove();
        ACTIVE_CLOCK.remove();
        ACTIVE_RANDOM.remove();
    }
}
