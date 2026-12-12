package com.demo.cached;

/** Reads {@link SharedRate#cached} by its inherited name: {@code GETSTATIC SharedRateReader.cached}. */
public final class SharedRateReader extends SharedRate {
    public static double read() {
        return cached;
    }
}
