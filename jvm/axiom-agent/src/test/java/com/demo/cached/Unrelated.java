package com.demo.cached;

public final class Unrelated {
    private static final double REST = RateFormula.restSeconds(2);

    private Unrelated() {}

    public static double rest() {
        return REST;
    }
}
