package com.demo.cached;

import java.util.concurrent.CountDownLatch;
import kotlin.Lazy;
import kotlin.LazyKt;

/** A {@code by lazy} whose initializer is still running when the test that started it ends. */
public final class SlowLazy {
    public static final class Gate {
        public static final CountDownLatch ENTERED = new CountDownLatch(1);
        public static final CountDownLatch RELEASE = new CountDownLatch(1);

        private Gate() {}
    }

    private final Lazy<Double> value = LazyKt.lazy(() -> {
        double rate = RateFormula.rate(2);
        Gate.ENTERED.countDown();
        try {
            Gate.RELEASE.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return rate;
    });

    public double value() {
        return value.getValue();
    }
}
