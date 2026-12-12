package com.demo.cached;

import kotlin.Lazy;
import kotlin.LazyKt;

/** {@code val values by lazy { ... }} in an object, as javac writes it. */
public final class LazyTable {
    private static final Lazy<double[]> VALUES =
            LazyKt.lazy(() -> new double[] {RateFormula.rate(0), RateFormula.rate(1)});

    private LazyTable() {}

    public static double second() {
        return VALUES.getValue()[1];
    }

    public static double first() {
        return VALUES.getValue()[0];
    }
}
