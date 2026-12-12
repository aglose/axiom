package com.demo.cached;

/** The control: initialized through the helper method that never changes. */
public final class PriceFloor {
    public static final int FLOOR = PriceRule.floor();

    private PriceFloor() {}
}
