package com.demo.cached;

import kotlin.Lazy;
import kotlin.LazyKt;

/** Its static initializer survives a lazy that throws, and computes the value another way. */
public final class RecoveringInit {
    private static final Lazy<Double> BROKEN = LazyKt.lazy(() -> {
        throw new IllegalStateException("no value");
    });
    private static final double VALUE;

    static {
        double v;
        try {
            v = BROKEN.getValue();
        } catch (IllegalStateException e) {
            v = RateFormula.rate(3);
        }
        VALUE = v;
    }

    private RecoveringInit() {}

    public static double value() {
        return VALUE;
    }
}
