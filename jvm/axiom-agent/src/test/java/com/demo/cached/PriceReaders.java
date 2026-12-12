package com.demo.cached;

/** What a test method does with a cached value: it reads the field and calls nothing. */
public final class PriceReaders {
    private PriceReaders() {}

    public static int total() {
        return PriceList.TOTAL;
    }

    public static int doubled() {
        return PriceIndex.DOUBLED;
    }

    public static int floor() {
        return PriceFloor.FLOOR;
    }
}
