package com.demo.cached;

/** Computes in its constructor; a test class typically builds one in a field initializer. */
public final class Scale {
    private final double weight;

    public Scale(int percent) {
        this.weight = RateFormula.rate(percent);
    }

    public double read() {
        return weight;
    }
}
