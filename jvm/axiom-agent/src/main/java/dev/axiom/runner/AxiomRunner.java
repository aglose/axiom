package dev.axiom.runner;

import dev.axiom.cli.AxiomMain;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Direct parallel JVM test runner ({@code axiom run}, {@code axiom daemon}).
 *
 * <ul>
 *   <li><b>Forked workers ({@link ForkedRun}, {@link WorkerLauncher}, {@link AxiomWorkerMain}):</b>
 *       the normal path. Each worker JVM serves one Gradle test task and is started the way
 *       Gradle starts that task's test JVM: in the task's working directory, with the test
 *       runtime classpath as the application class path and the task's system properties and
 *       JVM arguments on the command line. Workers run in parallel, sized by the memory that
 *       is available and watched while they run.</li>
 *   <li><b>In-process ({@link WarmPool}):</b> a handful of pure-JVM classes run inside this
 *       JVM through per-module class loaders. This is what keeps {@link AxiomDaemon} at tens of
 *       milliseconds per request; {@code axiom run} uses it only with {@code --in-process}.</li>
 *   <li><b>Frameworks ({@link TestExecution}):</b> JUnit 4 and Robolectric through one JUnit 4
 *       runner per class; Jupiter, ArchUnit and {@code [engine:...]} unique ids through the
 *       JUnit Platform launcher.</li>
 * </ul>
 */
public final class AxiomRunner {

    private static final Object SYSPROP_LOCK = new Object();
    private static final int MAX_LIVE_LOADERS_PER_THREAD = 2;
    private static final int FORK_CHUNK_MAX_CLASSES = 20;
    private static final int CHUNKS_PER_WORKER = 8;
    private static final long MIN_CHUNK_US = 250_000L;
    /** A comma, when it is followed by the start of another test id. */
    private static final Pattern TEST_ID_SEPARATOR = Pattern.compile(",(?=\\s*(?:[\\w$.]+#|\\[engine:))");
    private static final String DEFAULT_WORKER_HEAP = "2g";
    /** Smallest heap the automatic sizing will give a worker before it starts fewer workers instead. */
    private static final String MIN_AUTO_WORKER_HEAP = "1g";
    /** Heap of the one-class worker that runs classes a normal worker is too small for. */
    private static final String DEFAULT_HEAVY_HEAP = "4g";
    /** Share of the available memory that is left alone, and the least that is left alone. */
    private static final int MEMORY_RESERVE_PERCENT = 15;
    private static final long MIN_MEMORY_RESERVE_BYTES = 2L * 1024L * 1024L * 1024L;
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final long MIB = 1024L * 1024L;
    /** Present in the constant pool of every class that uses ArchUnit, which imports whole classpaths. */
    private static final byte[] ARCHUNIT_MARKER = "com/tngtech/archunit/".getBytes(StandardCharsets.US_ASCII);
    /** Metaspace, code cache, thread stacks and native memory budgeted per worker on top of its heap. */
    private static final long WORKER_NON_HEAP_BYTES = GIB / 2L;

    private AxiomRunner() {}

    /**
     * How Gradle launches the test JVM of a task, from the seventh manifest column. Everything
     * is optional: a manifest written by an older export script has none of it.
     *
     * @param workingDir the task's working directory, or null (then the module directory is used)
     * @param javaExecutable the java binary the task launches (its toolchain), or null
     * @param jvmArgs the task's JVM arguments other than heap sizes, agents and the system
     *     properties that are in the properties column
     * @param testClassesDirs the directories Gradle scans for this task's test classes
     * @param forkEvery classes per test JVM, or 0 for one JVM for the whole task
     * @param tmpDir the task's temporary directory, or null. Gradle passes {@code <tmpDir>/work} as
     *     {@code org.gradle.internal.worker.tmpdir} (ProjectBuilder and TestKit use it);
     *     {@code java.io.tmpdir} stays the JVM's default
     */
    public record Launch(
            Path workingDir,
            String javaExecutable,
            List<String> jvmArgs,
            List<Path> testClassesDirs,
            long forkEvery,
            Path tmpDir) {
        public static final Launch NONE = new Launch(null, null, List.of(), List.of(), 0L, null);

        /** Decodes the manifest column: Base64 of {@code key=value} lines; keys may repeat, unknown keys are ignored. */
        public static Launch decode(String base64) {
            if (base64 == null || base64.isBlank()) return NONE;
            String text;
            try {
                text = new String(Base64.getDecoder().decode(base64.trim()), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return NONE;
            }
            Path workingDir = null;
            String java = null;
            List<String> jvmArgs = new ArrayList<>();
            List<Path> classesDirs = new ArrayList<>();
            long forkEvery = 0L;
            Path tmpDir = null;
            for (String line : text.split("\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq);
                String value = line.substring(eq + 1);
                try {
                    switch (key) {
                        case "workingDir" -> workingDir = value.isBlank() ? null : Path.of(value);
                        case "javaExecutable" -> java = value.isBlank() ? null : value;
                        case "jvmArg" -> {
                            if (!value.isEmpty()) jvmArgs.add(value);
                        }
                        case "testClassesDir" -> {
                            if (!value.isBlank()) classesDirs.add(Path.of(value));
                        }
                        case "forkEvery" -> forkEvery = Math.max(0L, parseLongOr(value, 0L));
                        case "tmpDir" -> tmpDir = value.isBlank() ? null : Path.of(value);
                        default -> {
                            // written by a newer export script
                        }
                    }
                } catch (RuntimeException badValue) {
                    // one unusable value must not cost the row
                }
            }
            return new Launch(workingDir, java, List.copyOf(jvmArgs), List.copyOf(classesDirs), forkEvery, tmpDir);
        }

        /** The manifest column for this launch (what the export script writes). */
        public String encode() {
            StringBuilder sb = new StringBuilder();
            if (workingDir != null) sb.append("workingDir=").append(workingDir).append('\n');
            if (javaExecutable != null) sb.append("javaExecutable=").append(javaExecutable).append('\n');
            for (Path d : testClassesDirs) sb.append("testClassesDir=").append(d).append('\n');
            sb.append("forkEvery=").append(forkEvery).append('\n');
            if (tmpDir != null) sb.append("tmpDir=").append(tmpDir).append('\n');
            for (String a : jvmArgs) sb.append("jvmArg=").append(a).append('\n');
            return Base64.getEncoder().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * One row of the manifest: one Gradle test task.
     *
     * @param moduleId the Gradle project path
     * @param key what the row is known by everywhere else: the project path, or the task path
     *     ({@code :app:testFreeDebugUnitTest}) when the project has several test tasks
     */
    public record ModuleClasspath(
            String moduleId,
            String taskName,
            Path moduleDir,
            List<URL> urls,
            List<String> rawEntries,
            Map<String, String> systemProperties,
            String maxHeap,
            Launch launch,
            String key) {
        public ModuleClasspath(String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, Map.of(), "", Launch.NONE, moduleId);
        }

        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, "", Launch.NONE, moduleId);
        }

        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties, String maxHeap) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap, Launch.NONE, moduleId);
        }

        /** The Gradle path of the test task, for example {@code :feature:foo:testDebugUnitTest}. */
        public String taskPath() {
            return (":".equals(moduleId) ? "" : moduleId) + ":" + taskName;
        }

        /** The directory the task's test JVM runs in: Gradle's default is the project directory. */
        public Path workingDir() {
            return launch.workingDir() != null ? launch.workingDir() : moduleDir;
        }

        ModuleClasspath withKey(String newKey) {
            return new ModuleClasspath(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap, launch, newKey);
        }
    }

    public record TestSpec(String className, String methodName, String uniqueId, long estimatedUs) {
        public TestSpec(String className, String methodName, long estimatedUs) {
            this(className, methodName, null, estimatedUs);
        }

        public String id() {
            return uniqueId != null ? uniqueId : (className + "#" + methodName);
        }
    }

    /**
     * @param notes things that are not failures but must not go unseen: a requested name that
     *     no longer exists and was covered by running its class, a class that only passed when
     *     run alone
     */
    public record RunSummary(
            int totalRequested,
            int passed,
            int failed,
            long setupMs,
            long execMs,
            long totalMs,
            List<String> failures,
            List<String> notes) {
        public RunSummary(
                int totalRequested, int passed, int failed, long setupMs, long execMs, long totalMs, List<String> failures) {
            this(totalRequested, passed, failed, setupMs, execMs, totalMs, failures, List.of());
        }
    }

    /** Parses either {@code fqcn#method} or a JUnit Platform unique ID ({@code [engine:...]}). */
    public static TestSpec parseTestSpec(String rawId, long estimatedUs) {
        TestExecution.Requested r = TestExecution.parse(rawId);
        return r == null ? null : new TestSpec(r.className(), r.methodName(), r.uniqueId(), estimatedUs);
    }

    /**
     * Reads test ids one per line. Each id is kept byte-for-byte: Kotlin backtick names can
     * end in a space or contain commas, and a trimmed id no longer matches its test.
     */
    public static List<String> readTestIdFile(Path file) throws IOException {
        List<String> ids = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank()) ids.add(line);
        }
        return ids;
    }

    /**
     * Splits a comma-separated {@code --tests} value. A comma only separates ids where a new id
     * starts ({@code fqcn#} or {@code [engine:}), so commas inside a test name are kept. Whitespace
     * after a separating comma is dropped; whitespace before it stays with the name, so a name that
     * ends in a space is best passed through {@code --tests @file}.
     */
    public static List<String> splitTestIdList(String csv) {
        List<String> ids = new ArrayList<>();
        if (csv == null) return ids;
        for (String part : TEST_ID_SEPARATOR.split(csv)) {
            String id = part.stripLeading();
            if (!id.isBlank()) ids.add(id);
        }
        return ids;
    }

    /** Resolves a {@code --tests} value: {@code ALL}, {@code @file} (one id per line), or a comma-separated list. */
    public static List<String> parseTestsArg(String testsArg) throws IOException {
        if (testsArg.startsWith("@")) {
            return readTestIdFile(Path.of(testsArg.substring(1)));
        }
        if ("ALL".equalsIgnoreCase(testsArg)) {
            return List.of("ALL");
        }
        return splitTestIdList(testsArg);
    }

    /** Parses a JVM-style memory size ({@code 2g}, {@code 1536m}, {@code 512k}, or plain bytes); -1 if unparseable. */
    public static long parseMemorySize(String text) {
        if (text == null || text.isBlank()) return -1L;
        String t = text.trim().toLowerCase(java.util.Locale.ROOT);
        long unit = 1L;
        char last = t.charAt(t.length() - 1);
        if (last == 'k') unit = 1024L;
        else if (last == 'm') unit = 1024L * 1024L;
        else if (last == 'g') unit = 1024L * 1024L * 1024L;
        if (unit != 1L) t = t.substring(0, t.length() - 1);
        try {
            return Long.parseLong(t) * unit;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * How many forked workers to start and the max heap each gets.
     *
     * @param heavyHeap max heap of the one-class worker for classes that need more than {@code heap}
     * @param budgetBytes memory all workers together may use, or {@code <= 0} if unknown
     */
    public record WorkerSizing(int workers, String heap, String reason, String heavyHeap, long budgetBytes) {}

    /**
     * Memory left alone when none is asked for: {@value #MEMORY_RESERVE_PERCENT}% of what is
     * available, at least 2 GiB, never more than half. It is the margin for what axiom does not
     * control: Gradle and Kotlin daemons that are still alive and may grow, and worker memory
     * outside the Java heap that exceeds its estimate.
     */
    public static long defaultMemoryReserve(long availableBytes) {
        if (availableBytes <= 0L) return 0L;
        return Math.min(availableBytes / 2L,
                Math.max(MIN_MEMORY_RESERVE_BYTES, availableBytes * MEMORY_RESERVE_PERCENT / 100L));
    }

    /**
     * A JVM of the build that is still alive next to the test run.
     *
     * @param maxHeapBytes its {@code -Xmx}, or -1 if it has none on its command line
     * @param rssBytes the memory it holds now, or -1 if that cannot be read (anywhere but Linux)
     */
    public record BuildDaemon(long pid, String kind, long maxHeapBytes, long rssBytes) {}

    private static final String[][] BUILD_DAEMON_MAINS = {
        {"org.gradle.launcher.daemon.bootstrap.GradleDaemon", "Gradle daemon"},
        {"org.jetbrains.kotlin.daemon.KotlinCompileDaemon", "Kotlin daemon"},
        {"worker.org.gradle.process.internal.worker.GradleWorkerMain", "Gradle worker"},
    };

    /** Gradle daemons, Kotlin compile daemons and Gradle worker processes of this user that are running now. */
    public static List<BuildDaemon> findBuildDaemons() {
        List<BuildDaemon> out = new ArrayList<>();
        long self = ProcessHandle.current().pid();
        try {
            ProcessHandle.allProcesses().forEach(ph -> {
                if (ph.pid() == self) return;
                String[] args = ph.info().arguments().orElse(null);
                BuildDaemon d = args == null ? null : describeBuildDaemon(ph.pid(), args, Path.of("/proc"));
                if (d != null) out.add(d);
            });
        } catch (RuntimeException e) {
            // Listing processes is a courtesy: without it the default reserve applies
        }
        return out;
    }

    /** The daemon a JVM command line belongs to, or null if it is something else. */
    public static BuildDaemon describeBuildDaemon(long pid, String[] args, Path procRoot) {
        String kind = null;
        long maxHeap = -1L;
        for (String a : args) {
            if (a.startsWith("-Xmx")) maxHeap = parseMemorySize(a.substring(4));
            for (String[] main : BUILD_DAEMON_MAINS) {
                if (a.equals(main[0])) kind = main[1];
            }
        }
        if (kind == null) return null;
        long rss = -1L;
        for (String line : readLines(procRoot.resolve(Long.toString(pid)).resolve("status"))) {
            if (line.startsWith("VmRSS:")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) rss = parseLongOr(parts[1], -1L) * 1024L;
            }
        }
        return new BuildDaemon(pid, kind, maxHeap, rss);
    }

    /**
     * How much the daemons can still grow: for each, its max heap (plus a quarter for what a
     * JVM uses outside the heap) minus what it holds now. A daemon whose numbers are unknown
     * counts as 0.
     */
    public static long daemonGrowthBytes(List<BuildDaemon> daemons) {
        long growth = 0L;
        for (BuildDaemon d : daemons) {
            if (d.maxHeapBytes() <= 0L || d.rssBytes() < 0L) continue;
            growth += Math.max(0L, d.maxHeapBytes() + d.maxHeapBytes() / 4L - d.rssBytes());
        }
        return growth;
    }

    /**
     * The reserve when build daemons are alive: the default plus what they can still grow by,
     * though never more than doubled and never more than half of what is available. An idle
     * daemon does not grow, so its full headroom would starve the run for nothing; a busy one
     * is caught while the tests run, when workers are paused as memory gets short.
     */
    public static long reserveWithDaemons(long availableBytes, long daemonGrowthBytes) {
        long base = defaultMemoryReserve(availableBytes);
        if (availableBytes <= 0L) return base;
        long extra = Math.min(Math.max(0L, daemonGrowthBytes), base);
        return Math.min(availableBytes / 2L, base + extra);
    }

    public static WorkerSizing sizeWorkers(int cpus, long availableBytes, Integer explicitThreads, String explicitHeap) {
        return sizeWorkers(cpus, availableBytes, explicitThreads, explicitHeap, -1L, null);
    }

    /**
     * Sizes the forked worker pool for speed first: one worker per CPU, and the heap is what gives
     * way when memory is short.
     *
     * <p>The budget for all workers together is the memory that is available right now minus a
     * reserve ({@link #defaultMemoryReserve} unless given); each worker is budgeted its max heap
     * plus {@code WORKER_NON_HEAP_BYTES}.
     * <ul>
     *   <li>Nothing given: keep {@code cpus} workers and shrink the heap from
     *       {@value #DEFAULT_WORKER_HEAP} down to {@value #MIN_AUTO_WORKER_HEAP}; only below that
     *       floor is the worker count reduced.</li>
     *   <li>{@code explicitHeap} only: that heap is used and the worker count is what fits.</li>
     *   <li>{@code explicitThreads} only: that count is used and the heap is what fits (never
     *       below the floor).</li>
     *   <li>Both given, or memory unknown: used as given.</li>
     * </ul>
     *
     * <p>The heavy heap ({@value #DEFAULT_HEAVY_HEAP} unless given) is not added to the budget:
     * a class that needs it waits until enough normal workers have stopped, so it is only capped
     * to what the budget can hold at all.
     *
     * @param availableBytes memory available to new processes, or {@code <= 0} if unknown
     * @param reserveBytes memory to leave alone, or {@code < 0} for the default
     * @param explicitHeavyHeap heap for classes that need a large one, or null for the default
     */
    public static WorkerSizing sizeWorkers(
            int cpus, long availableBytes, Integer explicitThreads, String explicitHeap,
            long reserveBytes, String explicitHeavyHeap) {
        int workers = Math.max(1, explicitThreads != null ? explicitThreads : cpus);
        String heap = explicitHeap != null ? explicitHeap : DEFAULT_WORKER_HEAP;
        String heavy = explicitHeavyHeap != null ? explicitHeavyHeap : DEFAULT_HEAVY_HEAP;
        long heapBytes = parseMemorySize(heap);
        if (availableBytes <= 0L || heapBytes <= 0L) {
            return new WorkerSizing(workers, heap, "available memory unknown", heavy, -1L);
        }
        long reserve = Math.min(availableBytes, reserveBytes >= 0L ? reserveBytes : defaultMemoryReserve(availableBytes));
        long budget = availableBytes - reserve;
        String avail = String.format(java.util.Locale.ROOT, "%.1f GiB available, %.1f GiB of it kept free",
                availableBytes / (double) GIB, reserve / (double) GIB);
        if (explicitHeavyHeap == null) {
            // Never more than the whole budget can hold; never less than a normal worker
            long cap = Math.max(parseMemorySize(MIN_AUTO_WORKER_HEAP), budget - WORKER_NON_HEAP_BYTES);
            if (parseMemorySize(heavy) > cap) heavy = (cap / MIB / 64L * 64L) + "m";
        }
        if (explicitThreads != null && explicitHeap != null) {
            return new WorkerSizing(workers, heap, "as requested; " + avail, heavy, budget);
        }
        if (explicitHeap != null) {
            int fit = (int) Math.max(1L, Math.min(workers, budget / (heapBytes + WORKER_NON_HEAP_BYTES)));
            return new WorkerSizing(fit, heap, fit < workers ? "worker count limited by memory, " + avail : avail, heavy, budget);
        }
        long floor = parseMemorySize(MIN_AUTO_WORKER_HEAP);
        long perWorkerHeap = budget / workers - WORKER_NON_HEAP_BYTES;
        if (perWorkerHeap >= heapBytes) {
            return new WorkerSizing(workers, heap, avail, heavy, budget);
        }
        if (perWorkerHeap >= floor || explicitThreads != null) {
            long mb = Math.max(floor, perWorkerHeap) / MIB / 64L * 64L;
            return new WorkerSizing(workers, mb + "m", "heap reduced to keep every worker, " + avail, heavy, budget);
        }
        int fit = (int) Math.max(1L, Math.min(workers, budget / (floor + WORKER_NON_HEAP_BYTES)));
        return new WorkerSizing(fit, MIN_AUTO_WORKER_HEAP, "worker count limited by memory, " + avail, heavy, budget);
    }

    /** Max heap given to each forked worker ({@code -Daxiom.worker.xmx}, default {@code 2g}). */
    public static String workerHeap() {
        return System.getProperty("axiom.worker.xmx", DEFAULT_WORKER_HEAP);
    }

    /** Max heap of the one-class worker for heavy classes ({@code -Daxiom.worker.heavy.xmx}, default {@code 4g}). */
    public static String heavyWorkerHeap() {
        return System.getProperty("axiom.worker.heavy.xmx", DEFAULT_HEAVY_HEAP);
    }

    /**
     * Memory accounting of one forked run, in MiB. A normal worker holds {@code normalMb}
     * permits while its JVM is alive, a heavy-class worker holds its own, larger amount, and
     * together they never hold more than {@code totalMb}.
     */
    record MemoryPlan(long heapBytes, String heavyHeap, long heavyBytes, int normalMb, int totalMb) {

        static MemoryPlan of(int workers, String heap, String heavyHeap, long budgetBytes) {
            long heapBytes = parseMemorySize(heap);
            if (heapBytes <= 0L) heapBytes = parseMemorySize(DEFAULT_WORKER_HEAP);
            long heavyBytes = parseMemorySize(heavyHeap);
            if (heavyBytes < heapBytes) {
                heavyBytes = heapBytes;
                heavyHeap = heap;
            }
            int normalMb = (int) ((heapBytes + WORKER_NON_HEAP_BYTES) / MIB);
            // Explicit --threads/--worker-heap are honoured even past the budget
            long totalMb = Math.max((long) workers * normalMb, (heavyBytes + WORKER_NON_HEAP_BYTES) / MIB);
            if (budgetBytes > 0L) totalMb = Math.max(totalMb, budgetBytes / MIB);
            return new MemoryPlan(heapBytes, heavyHeap, heavyBytes, normalMb, (int) Math.min(Integer.MAX_VALUE, totalMb));
        }

        /** Heap for a heavy class of a module whose Gradle test task asks for {@code moduleMaxHeap}. */
        String heavyHeapFor(String moduleMaxHeap) {
            long wanted = Math.max(heavyBytes, parseMemorySize(moduleMaxHeap));
            long cap = (long) totalMb * MIB - WORKER_NON_HEAP_BYTES;
            if (wanted > cap) wanted = cap;
            return wanted == heavyBytes ? heavyHeap : (wanted / MIB) + "m";
        }

        int permitsFor(String heap) {
            return (int) Math.min(totalMb, (parseMemorySize(heap) + WORKER_NON_HEAP_BYTES) / MIB);
        }
    }

    /**
     * Watches the memory that is still available while tests run and remembers the lowest value,
     * so a run can say how close it came to the limit. Linux only (it needs the cgroup or
     * {@code /proc/meminfo} numbers); elsewhere {@link #lowestBytes} stays -1.
     */
    public static final class MemoryWatch implements Closeable {
        private final long startBytes;
        private volatile long lowest;
        private final Thread sampler;

        public MemoryWatch() {
            boolean linux = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux");
            this.startBytes = linux ? linuxAvailableBytes(Path.of("/proc"), Path.of("/sys/fs/cgroup")) : -1L;
            this.lowest = startBytes;
            if (startBytes <= 0L) {
                this.sampler = null;
                return;
            }
            this.sampler = new Thread(() -> {
                try {
                    while (true) {
                        Thread.sleep(500L);
                        long now = linuxAvailableBytes(Path.of("/proc"), Path.of("/sys/fs/cgroup"));
                        if (now > 0L && now < lowest) lowest = now;
                    }
                } catch (InterruptedException done) {
                    // closed
                }
            }, "axiom-memory-watch");
            this.sampler.setDaemon(true);
            this.sampler.start();
        }

        public long startBytes() {
            return startBytes;
        }

        /** Lowest available memory seen so far, or -1 if it cannot be measured here. */
        public long lowestBytes() {
            return startBytes <= 0L ? -1L : lowest;
        }

        @Override
        public void close() {
            if (sampler != null) sampler.interrupt();
        }
    }

    /**
     * Memory that new processes can use right now, or -1 if unknown.
     *
     * <p>On Linux this is the smallest of {@code MemAvailable} and, for every cgroup limit that
     * applies to this process, limit minus usage plus reclaimable page cache. It therefore sees
     * both a CI container's memory limit and what Gradle daemons that are still alive already
     * hold. Elsewhere it is 75% of physical memory.
     */
    public static long availableMemoryBytes() {
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            long linux = linuxAvailableBytes(Path.of("/proc"), Path.of("/sys/fs/cgroup"));
            if (linux > 0L) return linux;
        }
        try {
            java.lang.management.OperatingSystemMXBean os = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
                return sun.getTotalMemorySize() / 4L * 3L;
            }
        } catch (Throwable ignored) {
        }
        return -1L;
    }

    /** Linux available memory from {@code /proc/meminfo} and cgroup v2/v1 files under the given roots; -1 if none readable. */
    public static long linuxAvailableBytes(Path procRoot, Path cgroupRoot) {
        long best = -1L;
        for (String line : readLines(procRoot.resolve("meminfo"))) {
            if (line.startsWith("MemAvailable:")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2) best = minPositive(best, parseLongOr(parts[1], -1L) * 1024L);
            }
        }
        for (String line : readLines(procRoot.resolve("self/cgroup"))) {
            String[] parts = line.split(":", 3);
            if (parts.length < 3) continue;
            boolean v2 = parts[1].isEmpty();
            boolean v1Memory = Arrays.asList(parts[1].split(",")).contains("memory");
            if (!v2 && !v1Memory) continue;
            Path root = v2 ? cgroupRoot : cgroupRoot.resolve("memory");
            Path dir = root.resolve(parts[2].replaceFirst("^/+", "")).normalize();
            if (!dir.startsWith(root)) dir = root;
            // A limit on any ancestor applies too; in a container the own path may not be mounted
            for (Path d = dir; d != null && d.startsWith(root); d = d.getParent()) {
                best = minPositive(best, cgroupAvailable(d, v2));
                if (d.equals(root)) break;
            }
        }
        return best;
    }

    private static long cgroupAvailable(Path dir, boolean v2) {
        long limit = parseLongOr(firstLine(dir.resolve(v2 ? "memory.max" : "memory.limit_in_bytes")), -1L);
        long usage = parseLongOr(firstLine(dir.resolve(v2 ? "memory.current" : "memory.usage_in_bytes")), -1L);
        // "max" (v2) or a near-2^63 value (v1) means no limit at this level
        if (limit <= 0L || usage < 0L || limit > (1L << 60)) return -1L;
        long fileCache = 0L;
        for (String line : readLines(dir.resolve("memory.stat"))) {
            String[] kv = line.split(" ");
            if (kv.length != 2) continue;
            String k = kv[0];
            if (v2 ? (k.equals("inactive_file") || k.equals("active_file"))
                    : (k.equals("total_inactive_file") || k.equals("total_active_file"))) {
                fileCache += parseLongOr(kv[1], 0L);
            }
        }
        return Math.max(1L, limit - Math.max(0L, usage - fileCache));
    }

    private static long minPositive(long a, long b) {
        if (b <= 0L) return a;
        return a <= 0L ? b : Math.min(a, b);
    }

    private static long parseLongOr(String text, long fallback) {
        try {
            return Long.parseLong(text.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String firstLine(Path file) {
        List<String> lines = readLines(file);
        return lines.isEmpty() ? "" : lines.get(0);
    }

    private static List<String> readLines(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Reads the manifest written by {@code axiom-export.init.gradle.kts}: one row per Gradle
     * test task, {@code module \t task \t moduleDir \t classpath [\t systemProperties
     * [\t maxHeap [\t launch]]]}. Rows of older export scripts (fewer columns) still load.
     *
     * <p>Rows are keyed by project path. A project with several test tasks (Android product
     * flavors, or {@code test} next to {@code testDebugUnitTest}) keeps every one of them,
     * each keyed by its task path.
     */
    public static Map<String, ModuleClasspath> readManifest(Path manifestFile) throws IOException {
        // The export task appends, so a manifest that was not deleted first repeats its rows: the last one is current
        Map<String, ModuleClasspath> rowsByTask = new LinkedHashMap<>();
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            // Columns beyond the seventh belong to a newer export and are ignored
            String[] parts = line.split("\t", -1);
            if (parts.length < 3) continue;
            String mod = parts[0];
            String task = parts[1];
            Path modDir = parts.length >= 4 && !parts[2].isBlank() ? Path.of(parts[2]) : null;
            String cpRaw = parts.length >= 4 ? parts[3] : parts[2];
            Map<String, String> sysProps = parts.length >= 5 && !parts[4].isBlank()
                    ? decodeSystemProperties(parts[4].trim())
                    : Map.of();

            String[] entries = cpRaw.split(Pattern.quote(File.pathSeparator));
            List<URL> urls = new ArrayList<>(entries.length);
            List<String> raw = new ArrayList<>(entries.length);
            for (String e : entries) {
                if (e.isBlank()) continue;
                File f = new File(e);
                if (f.exists()) {
                    urls.add(f.toURI().toURL());
                    raw.add(e);
                }
            }
            String maxHeap = parts.length >= 6 ? parts[5].trim() : "";
            Launch launch = parts.length >= 7 ? Launch.decode(parts[6]) : Launch.NONE;
            if (raw.isEmpty()) continue;
            // The same project path in two builds of a composite is two rows; the same row twice is an appended export
            rowsByTask.put(mod + "\t" + task + "\t" + modDir, new ModuleClasspath(mod, task, modDir, urls, raw, sysProps, maxHeap, launch, mod));
        }
        Map<String, Integer> tasksPerProject = new HashMap<>();
        Map<String, Set<String>> dirsPerPath = new HashMap<>();
        for (ModuleClasspath row : rowsByTask.values()) {
            tasksPerProject.merge(row.moduleId() + "\t" + row.moduleDir(), 1, Integer::sum);
            dirsPerPath.computeIfAbsent(row.moduleId(), k -> new HashSet<>()).add(String.valueOf(row.moduleDir()));
        }
        Map<String, ModuleClasspath> map = new LinkedHashMap<>();
        for (ModuleClasspath row : rowsByTask.values()) {
            String key = tasksPerProject.get(row.moduleId() + "\t" + row.moduleDir()) > 1 ? row.taskPath() : row.moduleId();
            // Builds of a composite can each have a project ":impl": the directory tells them apart
            if (dirsPerPath.get(row.moduleId()).size() > 1) key = key + KEY_DIR_SEPARATOR + row.moduleDir();
            map.put(key, row.withKey(key));
        }
        return map;
    }

    /** Not allowed in a Gradle project name, so it cannot be part of a project or task path. */
    private static final char KEY_DIR_SEPARATOR = '|';

    /**
     * The project path or task path a row key stands for inside its own Gradle build, which is
     * what {@code axiom-filter.init.gradle.kts} compares with.
     */
    public static String gradlePathOfKey(String key) {
        int at = key.indexOf(KEY_DIR_SEPARATOR);
        return at < 0 ? key : key.substring(0, at);
    }

    public static Map<String, String> decodeSystemProperties(String base64) {
        Map<String, String> props = new LinkedHashMap<>();
        if (base64 == null || base64.isBlank()) return props;
        byte[] decoded = Base64.getDecoder().decode(base64);
        String text = new String(decoded, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                props.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return props;
    }

    public static String encodeSystemProperties(Map<String, String> props) {
        if (props == null || props.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : props.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return Base64.getEncoder().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Where a test class lives: the manifest row (Gradle test task) that runs it, and its class file.
     *
     * @param moduleId the row's key: the project path, or the task path when the project has several test tasks
     */
    public record ClassLocation(String moduleId, Path classFile) {}

    /**
     * Top-level test classes of every row in the manifest, by fully qualified name. A class
     * that several rows have is listed under the first of them; {@link #indexTestClassRows}
     * has them all.
     */
    public static Map<String, ClassLocation> indexTestClasses(Map<String, ModuleClasspath> classpaths) {
        Map<String, ClassLocation> first = new HashMap<>();
        indexTestClassRows(classpaths).forEach((cls, rows) -> first.put(cls, rows.get(0)));
        return first;
    }

    /**
     * Every row that has each top-level test class, in manifest order.
     *
     * <p>A row's test classes are the ones in the directories Gradle scans for that task
     * ({@code testClassesDirs}, from the manifest). A manifest without them falls back to the
     * classpath directories that look like test output. The same class name in several rows is
     * normal (the same test in two product flavors, a copied test class), and each row's class
     * can have different tests, so all of them are kept: which one a recorded id came from is
     * not known, and running it wherever it exists never skips it.
     */
    public static Map<String, List<ClassLocation>> indexTestClassRows(Map<String, ModuleClasspath> classpaths) {
        List<ModuleClasspath> rows = new ArrayList<>(classpaths.values());
        // Each row is scanned on its own and the results are merged in manifest order, so the
        // outcome does not depend on which scan finishes first
        List<Map<String, Path>> perRow = rows.parallelStream().map(AxiomRunner::testClassesOf).toList();
        Map<String, List<ClassLocation>> index = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).key();
            perRow.get(i).forEach((cls, file) ->
                    index.computeIfAbsent(cls, k -> new ArrayList<>(1)).add(new ClassLocation(key, file)));
        }
        return index;
    }

    private static Map<String, Path> testClassesOf(ModuleClasspath row) {
        List<Path> roots = new ArrayList<>();
        for (Path dir : row.launch().testClassesDirs()) {
            if (Files.isDirectory(dir)) roots.add(dir);
        }
        if (roots.isEmpty()) {
            for (String entry : row.rawEntries()) {
                // build/classes/java/test, .../testFreeDebugUnitTest, tmp/kotlin-classes/debugUnitTest
                String lower = entry.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
                if (!entry.contains("Test") && !lower.substring(lower.lastIndexOf('/') + 1).contains("test")
                        && !lower.contains("/test/")) {
                    continue;
                }
                Path dir = Path.of(entry);
                if (Files.isDirectory(dir)) roots.add(dir);
            }
        }
        Map<String, Path> classes = new HashMap<>();
        for (Path root : roots) {
            try (var stream = Files.walk(root)) {
                stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String rel = root.relativize(p).toString();
                    String fqcn = rel.substring(0, rel.length() - 6).replace(File.separatorChar, '.');
                    if (!fqcn.contains("$")) classes.putIfAbsent(fqcn, p);
                });
            } catch (IOException | RuntimeException ignored) {
                // an unreadable directory has no tests to offer
            }
        }
        return classes;
    }

    /** The location of {@code className}; a nested class is found next to its outer class. */
    public static ClassLocation locate(Map<String, ClassLocation> index, String className) {
        ClassLocation direct = index.get(className);
        if (direct != null) return direct;
        int dollar = className.indexOf('$');
        if (dollar <= 0) return null;
        // Nested test classes (JUnit 4 Enclosed, Jupiter @Nested) live with their outer class
        ClassLocation outer = index.get(className.substring(0, dollar));
        return outer == null ? null : nestedIn(outer, className);
    }

    /** Every row that has {@code className}; empty if none does. */
    public static List<ClassLocation> locateAll(Map<String, List<ClassLocation>> index, String className) {
        List<ClassLocation> direct = index.get(className);
        if (direct != null) return direct;
        int dollar = className.indexOf('$');
        if (dollar <= 0) return List.of();
        List<ClassLocation> outers = index.get(className.substring(0, dollar));
        if (outers == null) return List.of();
        List<ClassLocation> nested = new ArrayList<>(outers.size());
        for (ClassLocation outer : outers) nested.add(nestedIn(outer, className));
        return nested;
    }

    private static ClassLocation nestedIn(ClassLocation outer, String className) {
        String simple = className.substring(className.lastIndexOf('.') + 1);
        return new ClassLocation(outer.moduleId(), outer.classFile().resolveSibling(simple + ".class"));
    }

    /** Public helper for CLI (`axiom select --manifest ... --gradle-filter-out ...`) to map test classes to modules. */
    public static Map<String, String> indexClassesToModules(Map<String, ModuleClasspath> classpaths) {
        Map<String, String> out = new HashMap<>();
        indexTestClasses(classpaths).forEach((cls, loc) -> out.put(cls, loc.moduleId()));
        return out;
    }

    /**
     * Whether a class should get the large heap up front instead of dying in a normal worker
     * first: it uses ArchUnit, whose importer holds a model of every class on the classpath.
     */
    static boolean needsLargeHeap(Path classFile) {
        try {
            return indexOf(Files.readAllBytes(classFile), ARCHUNIT_MARKER) >= 0;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** Why a worker JVM that sent no reply is gone, for the log and the failure text. */
    static String describeExit(Process proc, String heap) {
        try {
            if (!proc.waitFor(5, TimeUnit.SECONDS)) return "it stopped answering";
            int code = proc.exitValue();
            return switch (code) {
                // -XX:+ExitOnOutOfMemoryError
                case 3 -> "exit code 3: out of memory with -Xmx" + heap;
                case 137 -> "exit code 137: killed, usually by the memory limit of the container";
                case 134 -> "exit code 134: the JVM aborted";
                default -> "exit code " + code;
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    /**
     * A pool that stays alive between requests ({@code axiom daemon}). It keeps small requests
     * inside this JVM, which is what makes it fast, also when the manifest says how Gradle
     * launches the task: a test that needs its module's working directory or JVM arguments
     * belongs in {@code axiom run}.
     */
    public static WarmPool createWarmPool(Path manifestFile, Path goldenFile, int threads) throws IOException {
        return new WarmPool(manifestFile, goldenFile, threads, true);
    }

    public static RunSummary run(
            Path manifestFile,
            List<String> testIds,
            Path goldenFile,
            int threads) throws Exception {
        long t0 = System.nanoTime();
        try (WarmPool pool = new WarmPool(manifestFile, goldenFile, threads, false)) {
            long tSetup = System.nanoTime();
            RunSummary inner = pool.execute(testIds);
            long tEnd = System.nanoTime();
            return new RunSummary(
                    inner.totalRequested(),
                    inner.passed(),
                    inner.failed(),
                    (tSetup - t0) / 1_000_000L,
                    inner.execMs(),
                    (tEnd - t0) / 1_000_000L,
                    inner.failures(),
                    inner.notes());
        }
    }

    /**
     * A unit of work for one forked worker: tests of one manifest row, whole classes only.
     *
     * @param attempt how often a worker JVM has died on these tests
     * @param isolated a class that failed after other classes had run in the same JVM and is
     *     now run again alone in a fresh one
     */
    record ModuleChunk(String moduleId, List<TestSpec> specs, long totalUs, int attempt, boolean isolated) {
        ModuleChunk(String moduleId, List<TestSpec> specs, long totalUs, int attempt) {
            this(moduleId, specs, totalUs, attempt, false);
        }

        List<String> testIds() {
            List<String> ids = new ArrayList<>(specs.size());
            for (TestSpec s : specs) ids.add(s.id());
            return ids;
        }

        Set<String> classNames() {
            Set<String> names = new LinkedHashSet<>();
            for (TestSpec s : specs) names.add(s.className());
            return names;
        }
    }

    static List<ModuleChunk> planChunks(Map<String, List<TestSpec>> byModule, int workers) {
        return planChunks(byModule, workers, module -> FORK_CHUNK_MAX_CLASSES);
    }

    /**
     * Cuts each module's tests into chunks of whole classes, balanced by estimated run time.
     *
     * <p>A chunk is closed once it reaches the target time (total time / workers /
     * {@value #CHUNKS_PER_WORKER}, at least {@value #MIN_CHUNK_US} us) or the module's class
     * cap ({@value #FORK_CHUNK_MAX_CLASSES}, or the Gradle task's {@code forkEvery} if that is
     * smaller). Slow classes therefore get a chunk each and can run on different workers, while
     * fast classes are batched. Cutting by class count alone puts a module's 20 slowest classes
     * into one chunk, and that one chunk then sets the wall time of the whole run.
     *
     * <p>Within a chunk the classes run in the order of Gradle's scan of a test classes
     * directory ({@link #GRADLE_SCAN_ORDER}); tests that lean on a neighbour having run first
     * keep that neighbour more often than with any other order.
     */
    static List<ModuleChunk> planChunks(
            Map<String, List<TestSpec>> byModule, int workers, java.util.function.ToIntFunction<String> classCap) {
        long totalUs = 0L;
        for (List<TestSpec> specs : byModule.values()) {
            for (TestSpec s : specs) totalUs += s.estimatedUs();
        }
        long targetUs = Math.max(MIN_CHUNK_US, totalUs / Math.max(1, workers) / CHUNKS_PER_WORKER);

        List<ModuleChunk> chunks = new ArrayList<>();
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            int cap = Math.max(1, Math.min(FORK_CHUNK_MAX_CLASSES, classCap.applyAsInt(e.getKey())));
            Map<String, List<TestSpec>> byClass = new LinkedHashMap<>();
            Map<String, Long> classUs = new HashMap<>();
            for (TestSpec s : e.getValue()) {
                byClass.computeIfAbsent(s.className(), k -> new ArrayList<>()).add(s);
                classUs.merge(s.className(), s.estimatedUs(), Long::sum);
            }
            List<String> classes = new ArrayList<>(byClass.keySet());
            classes.sort((x, y) -> Long.compare(classUs.get(y), classUs.get(x)));

            List<String> current = new ArrayList<>();
            long currentUs = 0L;
            for (String cls : classes) {
                current.add(cls);
                currentUs += classUs.get(cls);
                if (currentUs >= targetUs || current.size() >= cap) {
                    chunks.add(chunkOf(e.getKey(), current, byClass, currentUs));
                    current = new ArrayList<>();
                    currentUs = 0L;
                }
            }
            if (!current.isEmpty()) {
                chunks.add(chunkOf(e.getKey(), current, byClass, currentUs));
            }
        }
        return chunks;
    }

    /**
     * The order in which Gradle's reproducible directory walk hands a task's test classes to
     * its workers: in each package the class files first, sorted by file name, then the
     * sub-packages, sorted and depth first. ({@code p.NestTest$Inner} comes before
     * {@code p.NestTest} because {@code $} sorts before the dot of {@code .class}.)
     */
    public static final Comparator<String> GRADLE_SCAN_ORDER = (a, b) -> {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            boolean xFile = i == x.length - 1;
            boolean yFile = i == y.length - 1;
            if (xFile != yFile) return xFile ? -1 : 1;
            int c = xFile ? (x[i] + ".class").compareTo(y[i] + ".class") : x[i].compareTo(y[i]);
            if (c != 0) return c;
        }
        return Integer.compare(x.length, y.length);
    };

    private static ModuleChunk chunkOf(
            String module, List<String> classes, Map<String, List<TestSpec>> byClass, long totalUs) {
        List<String> ordered = new ArrayList<>(classes);
        ordered.sort(GRADLE_SCAN_ORDER);
        List<TestSpec> specs = new ArrayList<>();
        for (String cls : ordered) specs.addAll(byClass.get(cls));
        return new ModuleChunk(module, specs, totalUs, 0);
    }

    /** One retry chunk per class of a chunk whose worker died. */
    static List<ModuleChunk> splitByClass(ModuleChunk chunk) {
        Map<String, List<TestSpec>> byClass = new LinkedHashMap<>();
        for (TestSpec s : chunk.specs()) {
            byClass.computeIfAbsent(s.className(), k -> new ArrayList<>()).add(s);
        }
        List<ModuleChunk> out = new ArrayList<>(byClass.size());
        for (List<TestSpec> specs : byClass.values()) {
            long us = 0L;
            for (TestSpec s : specs) us += s.estimatedUs();
            out.add(new ModuleChunk(chunk.moduleId(), specs, us, chunk.attempt() + 1));
        }
        return out;
    }

    /**
     * Hands chunks to workers. Loading a module (class loader, cold JIT, Robolectric sandbox) is
     * the expensive part of a chunk, so a worker keeps taking chunks of the module it has loaded.
     * When that module is done it moves to the module with the most remaining time per worker
     * already on it: untouched modules first, then helping out on the largest one.
     */
    static final class ChunkScheduler {
        private final Map<String, java.util.ArrayDeque<ModuleChunk>> pending = new LinkedHashMap<>();
        private final Map<String, Long> remainingUs = new HashMap<>();
        private final Map<String, Integer> workersOn = new HashMap<>();

        ChunkScheduler(List<ModuleChunk> chunks) {
            List<ModuleChunk> sorted = new ArrayList<>(chunks);
            sorted.sort(Comparator.comparingLong(ModuleChunk::totalUs).reversed());
            for (ModuleChunk c : sorted) {
                pending.computeIfAbsent(c.moduleId(), k -> new java.util.ArrayDeque<>()).addLast(c);
                remainingUs.merge(c.moduleId(), c.totalUs(), Long::sum);
            }
        }

        /** Next chunk for a worker whose loaded module is {@code loadedModule} (null if none); null when all work is handed out. */
        synchronized ModuleChunk next(String loadedModule) {
            if (loadedModule != null) {
                java.util.ArrayDeque<ModuleChunk> own = pending.get(loadedModule);
                if (own != null && !own.isEmpty()) {
                    return take(loadedModule, own);
                }
                workersOn.merge(loadedModule, -1, Integer::sum);
            }
            String best = null;
            double bestScore = -1.0;
            for (Map.Entry<String, java.util.ArrayDeque<ModuleChunk>> e : pending.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                double score = (double) Math.max(1L, remainingUs.getOrDefault(e.getKey(), 0L))
                        / (Math.max(0, workersOn.getOrDefault(e.getKey(), 0)) + 1);
                if (score > bestScore) {
                    bestScore = score;
                    best = e.getKey();
                }
            }
            if (best == null) return null;
            workersOn.merge(best, 1, Integer::sum);
            return take(best, pending.get(best));
        }

        private ModuleChunk take(String module, java.util.ArrayDeque<ModuleChunk> queue) {
            ModuleChunk c = queue.pollFirst();
            remainingUs.merge(module, -c.totalUs(), Long::sum);
            return c;
        }

        /** Puts retry chunks back at the front of their module's queue. */
        synchronized void requeue(List<ModuleChunk> chunks) {
            for (int i = chunks.size() - 1; i >= 0; i--) {
                ModuleChunk c = chunks.get(i);
                pending.computeIfAbsent(c.moduleId(), k -> new java.util.ArrayDeque<>()).addFirst(c);
                remainingUs.merge(c.moduleId(), c.totalUs(), Long::sum);
            }
        }

        /** A worker that stops working on {@code module} without asking for its next chunk. */
        synchronized void leave(String module) {
            if (module != null) workersOn.merge(module, -1, Integer::sum);
        }
    }

    /** Persistent warm execution pool supporting both fast in-process and scalable forked execution. */
    public static final class WarmPool implements Closeable {
        private final Path manifestFile;
        private final Map<String, ModuleClasspath> classpaths;
        private final Map<String, Long> durations = new HashMap<>();
        private final List<String> allGoldenTests = new ArrayList<>();
        private final Map<String, List<ClassLocation>> classIndex;
        private final int threads;
        /** Serves many requests (the daemon): start-up time counts for more than launch fidelity. */
        private final boolean warm;
        private final ExecutorService executor;
        private final WorkerLauncher launcher = new WorkerLauncher();
        private final List<URLClassLoader> allLoaders = Collections.synchronizedList(new ArrayList<>());
        private volatile ThreadLocal<LinkedHashMap<String, URLClassLoader>> workerLoaders =
                ThreadLocal.withInitial(WarmPool::newLruLoaderMap);

        WarmPool(Path manifestFile, Path goldenFile, int threads, boolean warm) throws IOException {
            this.manifestFile = manifestFile;
            this.warm = warm;
            this.classpaths = readManifest(manifestFile);
            if (goldenFile != null && Files.isRegularFile(goldenFile)) {
                AxiomMain.GoldenStore golden = AxiomMain.readGolden(goldenFile);
                for (AxiomMain.WitnessRecord r : golden.tests().values()) {
                    durations.put(r.testId(), r.durationUs());
                    allGoldenTests.add(r.testId());
                }
            }
            this.classIndex = indexTestClassRows(classpaths);
            this.threads = Math.max(1, threads);
            this.executor = Executors.newFixedThreadPool(this.threads);
        }

        private static LinkedHashMap<String, URLClassLoader> newLruLoaderMap() {
            return new LinkedHashMap<>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, URLClassLoader> eldest) {
                    if (size() > MAX_LIVE_LOADERS_PER_THREAD) {
                        try { eldest.getValue().close(); } catch (IOException ignored) {}
                        return true;
                    }
                    return false;
                }
            };
        }

        public void invalidateClassLoaders() {
            closeAllLoaders();
            this.workerLoaders = ThreadLocal.withInitial(WarmPool::newLruLoaderMap);
        }

        public RunSummary execute(List<String> requestedIds) throws Exception {
            long tStart = System.nanoTime();
            List<String> testIds = requestedIds;
            if (testIds.size() == 1 && "ALL".equalsIgnoreCase(testIds.get(0))) {
                testIds = allGoldenTests;
            }
            if (testIds.isEmpty()) {
                return new RunSummary(0, 0, 0, 0L, 0L, 0L, List.of());
            }

            Map<String, List<TestSpec>> byModule = new TreeMap<>();
            int matchedCount = 0;
            int inSeveralRows = 0;
            List<String> unmatched = new ArrayList<>();
            for (String rawId : testIds) {
                TestSpec spec = parseTestSpec(rawId, durations.getOrDefault(rawId, 1_000L));
                List<ClassLocation> rows = spec == null ? List.of() : locateAll(classIndex, spec.className());
                if (rows.isEmpty()) {
                    unmatched.add(rawId);
                    continue;
                }
                // The id does not say which test task recorded it, so it runs in every one that has the class
                for (ClassLocation row : rows) {
                    byModule.computeIfAbsent(row.moduleId(), k -> new ArrayList<>()).add(spec);
                }
                if (rows.size() > 1) inSeveralRows++;
                matchedCount++;
            }
            if (!unmatched.isEmpty() && matchedCount > 0) {
                // Not a failure (a deleted test stays in the golden store until the next snapshot),
                // but never silent: these ids were requested and did NOT run.
                System.err.printf(
                        "[axiom-runner] WARNING: %d of %d requested tests are on no module classpath and were NOT run, e.g. %s%n",
                        unmatched.size(), testIds.size(), unmatched.subList(0, Math.min(3, unmatched.size())));
            }
            if (inSeveralRows > 0) {
                System.err.printf(
                        "[axiom-runner] %d requested tests are in a class that several test tasks have (product flavors, or the same"
                                + " class name in two modules): they run in each of those tasks%n",
                        inSeveralRows);
            }

            // Fail closed: never silently exit 0 when tests were requested but 0 matched any classpath!
            if (matchedCount == 0) {
                throw new IllegalStateException(
                        "[axiom-runner] ERROR: 0 of " + testIds.size()
                                + " requested tests matched any module classpath in " + manifestFile
                                + " (indexed " + classIndex.size() + " classes across " + classpaths.size()
                                + " modules). Verify that axiom-export produced non-empty classpaths.");
            }

            int totalClasses = 0;
            boolean hasSysProps = false;
            boolean launchedLikeGradle = false;
            for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
                Set<String> clsSet = new LinkedHashSet<>();
                for (TestSpec s : e.getValue()) clsSet.add(s.className());
                totalClasses += clsSet.size();
                ModuleClasspath mcp = classpaths.get(e.getKey());
                if (mcp != null && !mcp.systemProperties().isEmpty()) {
                    hasSysProps = true;
                }
                // With launch details in the manifest the tests can run exactly as under Gradle
                // (working directory, JVM arguments, application class path), which only a forked
                // worker gives them
                if (mcp != null && mcp.launch() != Launch.NONE) {
                    launchedLikeGradle = true;
                }
            }

            boolean forceInProcess = Boolean.getBoolean("axiom.runner.inprocess");
            boolean forceForked = Boolean.getBoolean("axiom.runner.forked");
            boolean useForkedPool = !forceInProcess
                    && (forceForked || (launchedLikeGradle && !warm) || byModule.size() > 2 || totalClasses > 25
                            || (hasSysProps && threads > 1));

            if (useForkedPool) {
                return new ForkedRun(classpaths, classIndex, threads, executor, launcher)
                        .run(byModule, testIds.size(), tStart);
            }
            return executeInProcess(byModule, testIds.size(), tStart);
        }

        private RunSummary executeInProcess(
                Map<String, List<TestSpec>> byModule, int totalRequested, long tStart) throws Exception {
            record ClassBatch(String moduleId, String className, List<TestSpec> specs, long totalUs) {}
            List<ClassBatch> batches = new ArrayList<>();
            for (Map.Entry<String, List<TestSpec>> modEntry : byModule.entrySet()) {
                String mod = modEntry.getKey();
                Map<String, List<TestSpec>> byClass = new LinkedHashMap<>();
                for (TestSpec spec : modEntry.getValue()) {
                    byClass.computeIfAbsent(spec.className(), k -> new ArrayList<>()).add(spec);
                }
                for (Map.Entry<String, List<TestSpec>> ce : byClass.entrySet()) {
                    List<TestSpec> list = ce.getValue();
                    list.sort(Comparator.comparingLong(TestSpec::estimatedUs).reversed());
                    long sumUs = list.stream().mapToLong(TestSpec::estimatedUs).sum();
                    batches.add(new ClassBatch(mod, ce.getKey(), list, sumUs));
                }
            }
            batches.sort(Comparator.comparingLong(ClassBatch::totalUs).reversed());

            AtomicInteger passedCount = new AtomicInteger();
            AtomicInteger failedCount = new AtomicInteger();
            List<String> failures = Collections.synchronizedList(new ArrayList<>());
            List<String> notes = Collections.synchronizedList(new ArrayList<>());
            ClassLoader parent = ClassLoader.getPlatformClassLoader();
            ThreadLocal<LinkedHashMap<String, URLClassLoader>> localLoaders = this.workerLoaders;

            List<Callable<Void>> tasks = new ArrayList<>(batches.size());
            for (ClassBatch batch : batches) {
                ModuleClasspath mcp = classpaths.get(batch.moduleId());
                if (mcp == null) continue;
                tasks.add(() -> {
                    URLClassLoader cl = localLoaders.get().computeIfAbsent(batch.moduleId(), k -> {
                        URLClassLoader created = new URLClassLoader(mcp.urls().toArray(new URL[0]), parent);
                        allLoaders.add(created);
                        return created;
                    });
                    TestExecution.ClassResult r = executeClassBatchInProcess(cl, mcp, batch.className(), batch.specs());
                    passedCount.addAndGet(r.passed());
                    failedCount.addAndGet(r.failed());
                    failures.addAll(r.failures());
                    notes.addAll(r.notes());
                    return null;
                });
            }

            List<Future<Void>> futures = executor.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }

            long execMs = (System.nanoTime() - tStart) / 1_000_000L;
            return new RunSummary(
                    totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs, failures, notes);
        }

        private void closeAllLoaders() {
            synchronized (allLoaders) {
                for (URLClassLoader cl : allLoaders) {
                    try { cl.close(); } catch (IOException ignored) {}
                }
                allLoaders.clear();
            }
        }

        @Override
        public void close() {
            executor.shutdownNow();
            closeAllLoaders();
            launcher.close();
        }
    }

    /**
     * Runs one class inside this JVM. This is the fast path for a handful of pure-JVM tests and
     * for the daemon; it cannot give tests their module's working directory or JVM arguments,
     * so rows whose manifest has launch details always run forked instead.
     */
    private static TestExecution.ClassResult executeClassBatchInProcess(
            URLClassLoader cl, ModuleClasspath mcp, String className, List<TestSpec> specs) {
        List<TestExecution.Requested> requested = new ArrayList<>(specs.size());
        for (TestSpec s : specs) {
            requested.add(new TestExecution.Requested(s.className(), s.methodName(), s.uniqueId()));
        }
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            boolean needsSysPropLock = !mcp.systemProperties().isEmpty();
            if (!needsSysPropLock) {
                try {
                    needsSysPropLock = TestExecution.isRobolectricClass(cl.loadClass(className));
                } catch (Throwable ignored) {
                    // runClass reports a class that cannot be loaded
                }
            }
            if (needsSysPropLock) {
                synchronized (SYSPROP_LOCK) {
                    Map<String, String> previous = applySystemProperties(mcp.systemProperties());
                    try {
                        return TestExecution.runClass(cl, className, requested);
                    } finally {
                        restoreSystemProperties(previous);
                    }
                }
            }
            return TestExecution.runClass(cl, className, requested);
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    private static Map<String, String> applySystemProperties(Map<String, String> props) {
        Map<String, String> prev = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : props.entrySet()) {
            prev.put(e.getKey(), System.getProperty(e.getKey()));
            System.setProperty(e.getKey(), e.getValue());
        }
        return prev;
    }

    private static void restoreSystemProperties(Map<String, String> prev) {
        for (Map.Entry<String, String> e : prev.entrySet()) {
            if (e.getValue() == null) {
                System.clearProperty(e.getKey());
            } else {
                System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
