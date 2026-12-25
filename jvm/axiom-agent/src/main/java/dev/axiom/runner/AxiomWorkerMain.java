package dev.axiom.runner;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A worker JVM of {@link AxiomRunner}. It serves ONE Gradle test task and is started the way
 * Gradle starts that task's test JVM: the working directory is the task's working directory,
 * the test runtime classpath is the application class path, and the task's system properties
 * and JVM arguments are on the command line. Tests therefore see the same relative paths,
 * {@code java.class.path}, system class loader and properties as under Gradle.
 *
 * <p>Protocol, one line each way per chunk of work:
 * <pre>
 * coordinator: RUN_CHUNK \t base64(test ids, one per line) [\t PEAK_HEAP]
 * worker:      AXIOM_DONE \t base64(one line per class:
 *                  class \t passed \t failed \t base64(failures) \t base64(notes) \t stats
 *                  \t base64(outcomes) \t skipped [\t base64(stdout) \t base64(stderr) \t elapsed nanos CSV
 *                  \t base64(failures of the test) CSV])
 * </pre>
 * {@code outcomes} has one line per requested test of the class, {@code kind \t invocations \t id}
 * (see {@link TestExecution.Outcome}); the id comes last because a test name may hold a tab.
 * {@code stats} is {@code key=value} pairs separated by commas: {@code wallMs}, {@code maxHeap}
 * and, when the coordinator sent {@code PEAK_HEAP}, {@code gcMs} and {@code gcCount} (its collections,
 * 0 otherwise) and {@code peakHeap} (the most heap the class had in use, in bytes). A reader ignores keys it does not know, and a reply without the stats
 * column (an older worker) is still a valid reply.
 *
 * <p>Everything the tests print goes to stderr, so the protocol stream stays clean.
 */
public final class AxiomWorkerMain {

    public static final String PROTO_PREFIX = "AXIOM_DONE\t";
    /** Third field of a {@code RUN_CHUNK} line: measure the collections and the peak heap of each class. */
    public static final String WANT_PEAK_HEAP = "PEAK_HEAP";

    private AxiomWorkerMain() {}

    /** Prelink the runner and frameworks only. Test classes and SDK sandboxes are untouched. */
    private static void preload() throws ClassNotFoundException {
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        Class.forName("dev.axiom.runner.TestExecution", true, loader);
        for (String name : List.of("org.junit.runner.JUnitCore", "org.junit.platform.launcher.core.LauncherFactory",
                "org.robolectric.RobolectricTestRunner", "org.robolectric.internal.bytecode.Sandbox")) {
            try {
                Class.forName(name, false, loader);
            } catch (ClassNotFoundException ignored) {
                // A pure JUnit worker need not have Robolectric, or vice versa.
            }
        }
    }

    /** Keep crash diagnostics flowing to the coordinator even during XML capture. */
    private static final class Capture extends java.io.OutputStream {
        private static final int LIMIT = 64 * 1024;
        final PrintStream log;
        final java.io.ByteArrayOutputStream copy = new java.io.ByteArrayOutputStream();
        boolean truncated;

        Capture(PrintStream log) { this.log = log; }

        @Override public synchronized void write(int b) {
            log.write(b);
            if (copy.size() < LIMIT) copy.write(b);
            else truncated = true;
        }

        @Override public synchronized void write(byte[] b, int off, int len) {
            log.write(b, off, len);
            int n = Math.min(len, LIMIT - copy.size());
            copy.write(b, off, n);
            truncated |= n != len;
        }

        synchronized String text() {
            return copy.toString(StandardCharsets.UTF_8) + (truncated ? "\n[output truncated]\n" : "");
        }
    }

    public static void main(String[] args) throws Exception {
        // The name of the thread Gradle runs tests on; it shows up in logs, thread dumps and
        // the occasional assertion
        Thread.currentThread().setName("Test worker");
        if (args.length > 0) preload();
        boolean xml = Boolean.getBoolean("axiom.worker.xml");
        PrintStream log = System.err;
        PrintStream protoOut = System.out;
        System.setOut(System.err);

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ClassLoader loader = ClassLoader.getSystemClassLoader();
        String line;
        while ((line = in.readLine()) != null) {
            if ("QUIT".equals(line)) {
                break;
            }
            if (!line.startsWith("RUN_CHUNK\t")) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            String testsRaw = unb64(fields[1]);
            // Only heavy workers ask. Loading the management classes takes a normal worker longer than
            // many a test, and the peak listener costs a little on every collection
            boolean wantGc = fields.length > 2 && WANT_PEAK_HEAP.equals(fields[2]);
            boolean wantPeak = wantGc && followHeapPeak();

            // Group the requested tests by class, in the order they were sent
            Map<String, List<TestExecution.Requested>> byClass = new LinkedHashMap<>();
            for (String rawId : testsRaw.split("\n")) {
                // Never trim: a Kotlin backtick test name may legitimately end in a space
                if (rawId.isBlank()) continue;
                TestExecution.Requested spec = TestExecution.Requested.parseRequest(rawId);
                if (spec != null) {
                    byClass.computeIfAbsent(spec.className(), k -> new ArrayList<>()).add(spec);
                }
            }

            StringBuilder reply = new StringBuilder();
            for (Map.Entry<String, List<TestExecution.Requested>> ce : byClass.entrySet()) {
                Thread.currentThread().setContextClassLoader(loader);
                Thread.currentThread().setName("Test worker");
                long[] gcBefore = wantGc ? gcTotals() : new long[2];
                if (wantPeak) HeapPeak.reset();
                long start = System.nanoTime();
                Capture stdout = xml ? new Capture(log) : null;
                Capture stderr = xml ? new Capture(log) : null;
                if (xml) {
                    System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
                    System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
                }
                TestExecution.ClassResult r;
                try {
                    r = TestExecution.runClass(loader, ce.getKey(), ce.getValue());
                } finally {
                    if (xml) {
                        System.setOut(log);
                        System.setErr(log);
                    }
                }
                long wallMs = (System.nanoTime() - start) / 1_000_000L;
                long[] gcAfter = wantGc ? gcTotals() : new long[2];
                if (reply.length() > 0) reply.append('\n');
                reply.append(ce.getKey()).append('\t')
                        .append(r.passed()).append('\t')
                        .append(r.failed()).append('\t')
                        .append(b64(String.join("\n", flatten(r.failures())))).append('\t')
                        .append(b64(String.join("\n", flatten(r.notes())))).append('\t')
                        .append(stats(wallMs, gcAfter[0] - gcBefore[0], gcAfter[1] - gcBefore[1],
                                wantPeak ? HeapPeak.peak() : -1L, Runtime.getRuntime().maxMemory())).append('\t')
                        .append(b64(outcomeLines(ce.getValue(), r.outcomes()))).append('\t')
                        .append(r.skipped());
                if (xml) {
                    reply.append('\t').append(b64(stdout.text())).append('\t').append(b64(stderr.text())).append('\t');
                    for (TestExecution.Outcome outcome : r.outcomes()) reply.append(outcome.nanos()).append(',');
                    reply.append('\t');
                    for (TestExecution.Outcome outcome : r.outcomes()) {
                        reply.append(b64(String.join("\n", flatten(outcome.failures())))).append(',');
                    }
                }
            }
            // Leading newline prevents native/JNI output lacking a trailing '\n' from prefixing the reply
            // Not println: the task or a test may have set line.separator, and the runner reads lines
            protoOut.print("\n" + PROTO_PREFIX + b64(reply.toString()) + "\n");
            protoOut.flush();
        }
        exit();
    }

    /** The outcomes column of a reply: {@code kind \t invocations \t id} per requested test, in order. */
    static String outcomeLines(List<TestExecution.Requested> specs, List<TestExecution.Outcome> outcomes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < specs.size() && i < outcomes.size(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(outcomes.get(i).encode()).append('\t').append(specs.get(i).id());
        }
        return sb.toString();
    }

    /** The stats column of a reply; a negative peak is left out. */
    static String stats(long wallMs, long gcMs, long gcCount, long peakHeap, long maxHeap) {
        return "wallMs=" + wallMs + ",gcMs=" + gcMs + ",gcCount=" + gcCount
                + (peakHeap >= 0L ? ",peakHeap=" + peakHeap : "") + ",maxHeap=" + maxHeap;
    }

    /** Whether the peak heap can be followed; a JVM without {@code com.sun.management} cannot. */
    private static boolean followHeapPeak() {
        try {
            return HeapPeak.install();
        } catch (LinkageError e) {
            return false;
        }
    }

    /** Collector time in ms and number of collections since the JVM started, over all collectors. */
    private static long[] gcTotals() {
        long ms = 0L;
        long count = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            ms += Math.max(0L, gc.getCollectionTime());
            count += Math.max(0L, gc.getCollectionCount());
        }
        return new long[] {ms, count};
    }

    /**
     * The most heap in use while a class ran. The heap only grows between collections, so the
     * highest point is what was in use just before one of them; each collector reports that
     * in its notification. Without notifications (a JVM without {@code jdk.management}) the
     * peak is unknown.
     */
    private static final class HeapPeak {
        private static final AtomicLong PEAK = new AtomicLong();
        private static volatile boolean installed;

        /** Starts following the peak; false if this JVM cannot report it. */
        static synchronized boolean install() {
            if (installed) return true;
            try {
                Set<String> heapPools = new HashSet<>();
                for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
                    if (pool.getType() == MemoryType.HEAP) heapPools.add(pool.getName());
                }
                for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                    if (!(gc instanceof javax.management.NotificationEmitter emitter)) continue;
                    emitter.addNotificationListener((notification, handback) -> {
                        if (!com.sun.management.GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION
                                .equals(notification.getType())) return;
                        com.sun.management.GarbageCollectionNotificationInfo info =
                                com.sun.management.GarbageCollectionNotificationInfo.from(
                                        (javax.management.openmbean.CompositeData) notification.getUserData());
                        long used = 0L;
                        for (Map.Entry<String, MemoryUsage> e : info.getGcInfo().getMemoryUsageBeforeGc().entrySet()) {
                            if (heapPools.contains(e.getKey())) used += e.getValue().getUsed();
                        }
                        PEAK.accumulateAndGet(used, Math::max);
                    }, null, null);
                }
                installed = true;
            } catch (LinkageError | RuntimeException e) {
                // No GC notifications in this JVM: the peak stays unknown
            }
            return installed;
        }

        static void reset() {
            PEAK.set(heapUsed());
        }

        static long peak() {
            if (!installed) return -1L;
            return Math.max(PEAK.get(), heapUsed());
        }

        private static long heapUsed() {
            return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        }
    }

    /**
     * Ends the JVM the way Gradle ends a test worker: {@code System.exit}, so shutdown hooks
     * run but threads that tests left behind (executors, timers, OkHttp) cannot keep the
     * process alive. Returning from {@code main} would wait for every one of them, and the
     * coordinator would wait with it. A hook that hangs is cut short.
     */
    private static void exit() {
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ignored) {
                // halt anyway
            }
            Runtime.getRuntime().halt(0);
        }, "axiom-worker-exit");
        watchdog.setDaemon(true);
        watchdog.start();
        System.exit(0);
    }

    /** One line per entry: a failure text may span lines (stack traces, multi-line messages). */
    private static List<String> flatten(List<String> entries) {
        List<String> out = new ArrayList<>(entries.size());
        for (String e : entries) {
            out.add(e.replace("\r\n", " | ").replace('\n', ' ').replace('\r', ' '));
        }
        return out;
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String unb64(String s) {
        if (s == null || s.isBlank()) return "";
        return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }
}
