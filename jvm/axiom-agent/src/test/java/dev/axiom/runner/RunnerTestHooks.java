package dev.axiom.runner;

import java.util.function.LongSupplier;

/** Lets tests outside this package stand in for what the runner reads from the machine. */
public final class RunnerTestHooks {

    private RunnerTestHooks() {}

    /** What "memory available now" reads during a forked run, or null for the real numbers. */
    public static void memoryProbe(LongSupplier probe) {
        ForkedRun.memoryProbeOverride = probe;
    }
}
