package com.demo.cached;

/** A static field declared here, filled outside any initializer, read through a subclass. */
public class SharedRate {
    static double cached;

    public static double fill() {
        cached = RateFormula.rate(3);
        return cached;
    }
}
