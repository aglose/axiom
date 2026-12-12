package com.demo.cached;

public final class RateFormula {
    private RateFormula() {}

    /** The method the regression tests change. */
    public static double rate(int percent) {
        return 26.0 + percent * 3.0;
    }

    /** Never changed: what only depends on this must stay skipped. */
    public static double restSeconds(int level) {
        return 30.0 + level * 5.0;
    }
}
