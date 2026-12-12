package dev.axiom.runner;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * When things happened in one run, for comparing schedules: how long until the first failure
 * was known, when the normal workers had nothing left, when the last heavy class was done, and
 * what the worker JVMs cost.
 *
 * <p>One job that runs everything ({@code --lane all}) ends when its slowest heavy class ends,
 * however early the other tests were done. With these numbers one such run says what two jobs
 * ({@code --lane fast} and {@code --lane heavy}) would each have waited for, on the same tests.
 */
public final class RunTimeline {

    private volatile long startNanos = System.nanoTime();
    private final AtomicLong firstFailureNanos = new AtomicLong(-1L);
    private final AtomicLong normalDoneNanos = new AtomicLong(-1L);
    private final AtomicLong heavyDoneNanos = new AtomicLong(-1L);

    /** Sets the moment the run counts from. */
    void start(long nanoTime) {
        this.startNanos = nanoTime;
    }

    /** A failure is final (it will be in the summary). Returns the seconds since the run started. */
    double failure() {
        long now = System.nanoTime();
        firstFailureNanos.compareAndSet(-1L, now);
        return (now - startNanos) / 1e9;
    }

    /** A normal worker has reported a chunk. */
    void normalDone() {
        normalDoneNanos.set(System.nanoTime());
    }

    /** A heavy class is done, or its worker died. */
    void heavyDone() {
        heavyDoneNanos.set(System.nanoTime());
    }

    Snapshot snapshot(WorkerLauncher.JvmStats.Snapshot jvms) {
        return new Snapshot(
                sinceStartMs(firstFailureNanos.get()), sinceStartMs(normalDoneNanos.get()), sinceStartMs(heavyDoneNanos.get()),
                jvms.normal(), jvms.heavy(), jvms.aliveNanos() / 1_000_000L,
                jvms.cpuNanos() < 0L ? -1L : jvms.cpuNanos() / 1_000_000L);
    }

    private long sinceStartMs(long nanos) {
        return nanos < 0L ? -1L : Math.max(0L, (nanos - startNanos) / 1_000_000L);
    }

    /**
     * Times are milliseconds since the run started; -1 means it did not happen.
     *
     * @param firstFailureMs when the first failure was final
     * @param normalDoneMs when the last chunk of a normal worker was reported
     * @param heavyDoneMs when the last heavy class was done
     * @param normalJvms normal worker JVMs started
     * @param heavyJvms heavy worker JVMs started
     * @param jvmAliveMs how long all worker JVMs together were alive: what the run occupied
     * @param jvmCpuMs CPU time of the worker JVMs that were alive when they were stopped (one
     *     that died or was killed is not counted), or -1 if the platform does not tell
     */
    public record Snapshot(
            long firstFailureMs, long normalDoneMs, long heavyDoneMs,
            int normalJvms, int heavyJvms, long jvmAliveMs, long jvmCpuMs) {

        /** For a run inside this JVM: no workers, and everything is done when the run is. */
        public static Snapshot inProcess(long firstFailureMs, long doneMs) {
            return new Snapshot(firstFailureMs, doneMs, -1L, 0, 0, 0L, -1L);
        }

        /** The line {@code axiom run} prints after its summary. */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append(firstFailureMs < 0L ? "no failure" : "first failure at " + seconds(firstFailureMs));
            if (normalDoneMs >= 0L) sb.append(" | normal workers done at ").append(seconds(normalDoneMs));
            if (heavyDoneMs >= 0L) sb.append(" | heavy classes done at ").append(seconds(heavyDoneMs));
            if (normalJvms + heavyJvms > 0) {
                sb.append(" | worker JVMs: ").append(normalJvms).append(" normal");
                if (heavyJvms > 0) sb.append(" + ").append(heavyJvms).append(" heavy");
                sb.append(", ").append(seconds(jvmAliveMs)).append(" alive");
                if (jvmCpuMs >= 0L) sb.append(", ").append(seconds(jvmCpuMs)).append(" CPU");
            }
            return sb.toString();
        }

        private static String seconds(long ms) {
            return String.format(Locale.ROOT, "%.1f s", ms / 1000.0);
        }
    }
}
