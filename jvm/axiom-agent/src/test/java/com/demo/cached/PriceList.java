package com.demo.cached;

/**
 * A {@code static final} that is not a compile-time constant: its initializer's bytecode stays
 * the same when {@code rate} changes, its value does not. Readers read the field itself and call
 * nothing of this class.
 */
public final class PriceList {
    public static final int TOTAL = PriceRule.rate();

    private PriceList() {}
}
