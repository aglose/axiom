package com.demo.cached;

import kotlin.Lazy;
import kotlin.LazyKt;

/** An instance-level {@code by lazy}: one call site, a different lazy per instance. */
public final class LazyHolder {
    private final Lazy<Double> value;

    public LazyHolder(boolean rest) {
        value = LazyKt.lazy(() -> rest ? RateFormula.restSeconds(1) : RateFormula.rate(1));
    }

    public double value() {
        return value.getValue();
    }
}
