package com.demo.cached;

/** A static field that another class's static initializer fills. */
public final class Registry {
    static double value;

    private Registry() {}

    public static double get() {
        return value;
    }
}
