package com.demo.cached;

/** A helper that static initializers call: one method the regression tests change, one they leave alone. */
public final class PriceRule {
    private PriceRule() {}

    /** The method the regression tests change (7 becomes 8). */
    public static int rate() {
        return 7;
    }

    /** Never changed: a reader of what only this computed must stay skipped. */
    public static int floor() {
        return 1;
    }
}
