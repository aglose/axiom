package com.demo.cached;

import java.util.concurrent.CountDownLatch;

/** Its static initializer waits for {@link Gate#release}: a test can end while it still runs. */
public final class SlowInit {
    private static final double VALUE;

    static {
        Gate.ENTERED.countDown();
        try {
            Gate.RELEASE.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        VALUE = RateFormula.rate(4);
    }

    private SlowInit() {}

    public static double value() {
        return VALUE;
    }

    public static final class Gate {
        public static final CountDownLatch ENTERED = new CountDownLatch(1);
        public static final CountDownLatch RELEASE = new CountDownLatch(1);

        private Gate() {}
    }
}
