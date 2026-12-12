package com.demo.created;

import java.util.function.IntUnaryOperator;

/** Code a method creates without running it: when it runs is up to whoever holds it. */
public final class Poller {
    private Poller() {}

    /** A lambda: its body is the synthetic method {@code lambda$later$0}. */
    public static Runnable later() {
        return () -> Target.value(1);
    }

    /** A method reference to another class. */
    public static IntUnaryOperator reference() {
        return Target::value;
    }

    /** An anonymous class ({@code Poller$1}, enclosed by this method), with a local class inside it. */
    public static Runnable anonymous() {
        return new Runnable() {
            @Override
            public void run() {
                class Step {
                    int go() {
                        return Target.value(2);
                    }
                }
                new Step().go();
            }
        };
    }

    /** Creates nothing. */
    public static int plain() {
        return 3;
    }
}
