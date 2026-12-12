package com.demo.cached;

import java.util.HashMap;
import java.util.Map;

/**
 * State the recorder does not follow field by field: an entry one test puts in a map that a
 * singleton holds, and a value left in a system property (state of the JDK, not instrumented).
 */
public final class RateCache {
    private static final Map<Integer, Double> RATES = new HashMap<>();

    private RateCache() {}

    public static void warm(int percent) {
        RATES.put(percent, RateFormula.rate(percent));
    }

    /** Never computes: reads what an earlier caller of {@link #warm} left. */
    public static double cached(int percent) {
        Double value = RATES.get(percent);
        return value == null ? -1 : value;
    }

    public static void publish(int percent) {
        System.setProperty("demo.cached.rate", Double.toString(RateFormula.rate(percent)));
    }

    public static double published() {
        return Double.parseDouble(System.getProperty("demo.cached.rate", "-1"));
    }
}
