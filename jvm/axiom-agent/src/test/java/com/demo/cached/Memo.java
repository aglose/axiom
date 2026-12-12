package com.demo.cached;

/** A hand-written cache in a static field: written outside the static initializer. */
public final class Memo {
    private static Double cached;

    private Memo() {}

    public static double get() {
        Double c = cached;
        if (c == null) {
            c = RateFormula.rate(10);
            cached = c;
        }
        return c;
    }

    public static void set(double value) {
        cached = value;
    }
}
