package com.demo.cached;

import java.util.function.IntToDoubleFunction;

/** Its values are computed once, by the static initializer, through a reference to {@code rate}. */
public final class RateTable {
    private static final double[] VALUES = build(RateFormula::rate);

    private RateTable() {}

    private static double[] build(IntToDoubleFunction formula) {
        double[] values = new double[44];
        for (int i = 0; i < values.length; i++) {
            values[i] = formula.applyAsDouble(i * 2);
        }
        return values;
    }

    public static double lastValue() {
        return VALUES[VALUES.length - 1];
    }

    public static double firstValue() {
        return VALUES[0];
    }
}
