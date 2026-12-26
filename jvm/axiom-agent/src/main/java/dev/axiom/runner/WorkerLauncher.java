package dev.axiom.runner;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Starts worker JVMs the way Gradle starts the test JVM of a {@code Test} task.
 *
 * <p>One worker serves one row of the manifest (one Gradle test task). Its process working
 * directory is the task's working directory, its application class path is the task's test
 * runtime classpath, and the task's system properties and JVM arguments are real command-line
 * arguments. A test that opens {@code src/test/resources/x.json}, an ArchUnit freeze store, a
 * {@code ClassLoader.getSystemResource} lookup or a {@code java.class.path} scan therefore
 * behaves as it does under Gradle. None of that can be had by setting {@code user.dir} or by
 * loading the classpath through a {@code URLClassLoader} inside a shared JVM: the JDK resolves
 * relative paths against the directory the process was started in.
 *
 * <p>The only thing added to the classpath is a directory with the worker classes
 * ({@link AxiomWorkerMain}, {@link TestExecution}, {@link NestedClasses}, {@code junit4.Junit4ClassRun}), last, so
 * the rest of Axiom (the agent, its relocated ASM, its JUnit Platform listener registration)
 * never becomes visible to tests.
 */
final class WorkerLauncher implements AutoCloseable {

    /** Packages (as resource prefixes) whose classes a worker JVM needs. */
    private static final String[] WORKER_CLASS_PREFIXES = {
        "dev/axiom/runner/AxiomWorkerMain", "dev/axiom/runner/TestExecution", "dev/axiom/runner/NestedClasses",
        "dev/axiom/runner/junit4/"
    };
    /** JVM arguments of a Gradle test task that the runner decides itself or must not repeat. */
    private static final String[] DROPPED_ARG_PREFIXES = {
        "-Xmx", "-Xms", "-agentlib:", "-agentpath:", "-XX:MaxHeapSize", "-XX:InitialHeapSize",
        "-XX:+HeapDumpOnOutOfMemoryError", "-XX:HeapDumpPath", "-XX:OnOutOfMemoryError", "-XX:+ExitOnOutOfMemoryError",
        "-XX:+CrashOnOutOfMemoryError", "-Xdebug", "-Xrunjdwp", "-Daxiom."
    };
    private static final int LAST_OUTPUT_BYTES = 4096;

    private final String defaultJava = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    private final List<String> extraJvmArgs;
    private final boolean trace;
    private final AtomicInteger workerIds = new AtomicInteger();
    /** What the worker JVMs of this launcher have cost so far. */
    final JvmStats stats = new JvmStats();
    final WorkerOptions options;
    private final PrewarmPool prewarm;
    private final Map<String, String> javaByExecutable = new ConcurrentHashMap<>();
    private Path runDir;
    private Path workerClasses;

    WorkerLauncher() {
        this(WorkerOptions.DEFAULT, 1);
    }

    WorkerLauncher(WorkerOptions options, int threads) {
        this.options = options;
        this.prewarm = options.prewarm() == 0 ? null : new PrewarmPool(this, Math.min(threads, options.prewarm()));
        this.extraJvmArgs = splitArgs(System.getProperty("axiom.worker.jvmargs", ""));
        this.trace = Boolean.getBoolean("axiom.runner.trace");
    }

    /** Whitespace-separated JVM arguments ({@code --worker-jvm-args}). */
    static List<String> splitArgs(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String a : text.trim().split("\\s+")) {
            if (!a.isEmpty()) out.add(a);
        }
        return out;
    }

    private synchronized Path runDir() throws IOException {
        if (runDir == null) {
            runDir = Files.createTempDirectory("axiom-run-");
        }
        return runDir;
    }

    /** A directory holding only the classes a worker needs, copied out of this JVM's classpath once per run. */
    private synchronized Path workerClasses() throws IOException {
        if (workerClasses != null) return workerClasses;
        Path out = Files.createDirectories(runDir().resolve("worker-classes"));
        Path source;
        try {
            source = Path.of(WorkerLauncher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | RuntimeException e) {
            throw new IOException("cannot locate Axiomatic's own classes: " + e, e);
        }
        int copied = 0;
        if (Files.isDirectory(source)) {
            try (var stream = Files.walk(source)) {
                for (Path p : (Iterable<Path>) stream.filter(Files::isRegularFile)::iterator) {
                    String rel = source.relativize(p).toString().replace(File.separatorChar, '/');
                    if (isWorkerClass(rel)) {
                        Path target = out.resolve(rel);
                        Files.createDirectories(target.getParent());
                        Files.copy(p, target);
                        copied++;
                    }
                }
            }
        } else {
            try (JarFile jar = new JarFile(source.toFile())) {
                for (Enumeration<JarEntry> e = jar.entries(); e.hasMoreElements(); ) {
                    JarEntry entry = e.nextElement();
                    if (entry.isDirectory() || !isWorkerClass(entry.getName())) continue;
                    Path target = out.resolve(entry.getName());
                    Files.createDirectories(target.getParent());
                    try (InputStream in = jar.getInputStream(entry)) {
                        Files.copy(in, target);
                    }
                    copied++;
                }
            }
        }
        if (copied == 0) {
            throw new IOException("no worker classes found in " + source);
        }
        workerClasses = out;
        return out;
    }

    private static boolean isWorkerClass(String resource) {
        if (!resource.endsWith(".class")) return false;
        for (String prefix : WORKER_CLASS_PREFIXES) {
            if (resource.startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * The JVM arguments of a worker, in command-line order, without the classpath.
     *
     * <ol>
     *   <li>the task's system properties, first as under Gradle: an argument file of the build
     *       can set the same ones, and wins;</li>
     *   <li>the Gradle task's own arguments from the manifest (assertions, {@code --add-opens},
     *       encoding and locale, anything the build sets), minus heap sizes and agents; without
     *       them, what Gradle adds by default: {@code -ea};</li>
     *   <li>what the runner decides: heap, die at once when out of memory, and for a normal
     *       worker a small start-up footprint, the serial collector and the fast compiler only;</li>
     *   <li>{@code --worker-jvm-args}, which therefore win.</li>
     * </ol>
     *
     * <p>Argument files ({@code @file}) are replaced by the arguments in them, see
     * {@link #expandArgFiles}.
     *
     * <p>A {@link Kind#HEAVY heavy} worker runs one class that holds a model of a whole
     * classpath in its heap (ArchUnit). It gets the JVM's own defaults for the collector and
     * the initial heap, as the Gradle test JVM has them, unless the build or
     * {@code --worker-jvm-args} picks a collector. The serial collector is the right choice
     * for many small single-threaded workers, but with a live set of several GiB close to the
     * max heap its single-threaded full collections take most of the run: an ArchUnit import
     * and check of 81,000 classes took 71 s (46 s of it in GC) with
     * {@code -Xmx4g -Xms64m -XX:+UseSerialGC} and 25 to 36 s (3 to 4 s in GC) with
     * {@code -Xmx4g} alone (G1).
     */
    List<String> jvmArgs(AxiomRunner.ModuleClasspath row, String heap, int workerId, Kind kind) {
        List<String> args = new ArrayList<>();
        // A flag of another JDK version in the build's arguments must not stop the worker from starting
        args.add("-XX:+IgnoreUnrecognizedVMOptions");
        for (Map.Entry<String, String> e : row.systemProperties().entrySet()) {
            args.add("-D" + e.getKey() + "=" + e.getValue());
        }
        // Everything below sees the arguments in the files, not the files
        Path dir = processDir(row);
        AxiomRunner.Launch launch = row.launch().withJvmArgs(row.expandedJvmArgs());
        List<String> extraJvmArgs = expandArgFiles(this.extraJvmArgs, dir);
        // --worker-jvm-args come last and win. A collector is the exception the JVM does not
        // settle by order: two of them stop it from starting ("Multiple garbage collectors
        // selected"), so one picked there replaces the build's.
        boolean ownGc = hasGcFlag(extraJvmArgs);
        if (row.launch().jvmArgs().isEmpty()) {
            args.add("-ea");
        } else {
            for (String a : launch.jvmArgs()) {
                if (!isDropped(a) && !(ownGc && isGcFlag(a))) args.add(a);
            }
        }
        args.add("-Xmx" + heap);
        if (kind == Kind.NORMAL) {
            // Start small and grow: most modules need a fraction of the max heap, and what a JVM
            // never touches is memory the next worker can have
            args.add("-Xms" + initialHeap(heap));
            // SerialGC avoids G1's per-worker GC thread pools and remembered-set RSS overhead across
            // many single-threaded workers; skipped if the build or --worker-jvm-args picks a GC.
            List<String> fromEnvironment = expandArgFiles(environmentOptions(row.envOverrides()), dir);
            if (!hasGcFlag(launch.jvmArgs()) && !hasGcFlag(extraJvmArgs) && !hasGcFlag(fromEnvironment)) {
                args.add("-XX:+UseSerialGC");
            }
            // A worker is gone before the optimizing compiler has paid for itself, and its threads take
            // CPU from the other workers: 473 s of CPU became 261 s for 868 tests, most of them Compose
            // on Robolectric. Whatever the build or --worker-jvm-args says about the compiler stands.
            if (!hasCompilerFlag(launch.jvmArgs()) && !hasCompilerFlag(extraJvmArgs)
                    && !hasCompilerFlag(fromEnvironment)) {
                args.add("-XX:TieredStopAtLevel=1");
                // On its own that flag cuts the code cache from 240 MB to 48 MB, too little for tests that run a
                // compiler, say. The size is address space: memory is used only for code that gets compiled.
                if (!hasCodeCacheSize(launch.jvmArgs()) && !hasCodeCacheSize(extraJvmArgs)
                        && !hasCodeCacheSize(fromEnvironment)) {
                    args.add("-XX:ReservedCodeCacheSize=240m");
                }
            }
        }
        // Die at once on OOM so the coordinator retries the class with more heap, instead of a
        // JVM that spins in GC until the CI runner goes down
        args.add("-XX:+ExitOnOutOfMemoryError");
        args.add("-XX:-UsePerfData");
        for (Map.Entry<String, String> e : AxiomRunner.taskFilterSystemProperties(launch).entrySet()) {
            args.add("-D" + e.getKey() + "=" + e.getValue());
        }
        // Gradle numbers its test workers; builds use this to keep parallel forks apart (ports, temp dirs)
        if (!row.systemProperties().containsKey("org.gradle.test.worker")) {
            args.add("-Dorg.gradle.test.worker=" + workerId);
        }
        // Gradle leaves java.io.tmpdir alone and gives ProjectBuilder and TestKit this directory
        if (launch.tmpDir() != null && !row.systemProperties().containsKey("org.gradle.internal.worker.tmpdir")) {
            Path work = launch.tmpDir().resolve("work");
            if (usableTmpDir(work)) args.add("-Dorg.gradle.internal.worker.tmpdir=" + work);
        }
        args.addAll(extraJvmArgs);
        return args;
    }

    /** The directory a row's worker is started in, or null for this JVM's own. */
    static Path processDir(AxiomRunner.ModuleClasspath row) {
        Path dir = row.workingDir();
        return dir != null && Files.isDirectory(dir) ? dir : null;
    }

    /**
     * Replaces every {@code @file} by the arguments in it. A worker's arguments are in a file of
     * their own, and the launcher takes an {@code @file} inside another one for the main class.
     * One that cannot be read, or is not UTF-8, stays for {@link #start} to hand to the launcher.
     *
     * @param dir what a relative path is resolved against, or null for this JVM's directory
     */
    static List<String> expandArgFiles(List<String> args, Path dir) {
        List<String> out = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("@")) {
                try {
                    Path file = Path.of(a.substring(1));
                    out.addAll(parseArgFile(Files.readString(dir == null ? file : dir.resolve(file))));
                    continue;
                } catch (IOException | InvalidPathException e) {
                    // the launcher reads it, or says what is wrong with it
                }
            }
            out.add(a);
        }
        return out;
    }

    private static boolean isDropped(String arg) {
        for (String prefix : DROPPED_ARG_PREFIXES) {
            if (arg.startsWith(prefix)) return true;
        }
        // An agent the tests need (Mockito's inline mock maker) stays; coverage and Axiom's own
        // recording agent are not part of a plain run
        if (arg.startsWith("-javaagent:")) {
            String lower = arg.toLowerCase(Locale.ROOT);
            return lower.contains("jacoco") || lower.contains("axiom-agent");
        }
        return false;
    }

    private static boolean hasGcFlag(List<String> args) {
        for (String a : args) {
            if (isGcFlag(a)) return true;
        }
        return false;
    }

    /** Options the worker's JVM reads from its environment, before the ones on its command line. */
    static List<String> environmentOptions(AxiomRunner.EnvOverrides overrides) {
        List<String> out = new ArrayList<>();
        for (String name : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            String value = System.getenv(name);
            if (overrides != null) {
                if (overrides.unset().contains(name)) value = null;
                value = overrides.set().getOrDefault(name, value);
            }
            // The JVM takes the quotes off an option
            if (value != null) out.addAll(splitArgs(value.replaceAll("[\"']", "")));
        }
        return out;
    }

    /**
     * Flags that pick the compilers or lay out the code cache for them. A file of options that was not
     * expanded may hold any of these, so it counts as one.
     */
    private static boolean hasCompilerFlag(List<String> args) {
        for (String a : args) {
            if (a.startsWith("-XX:TieredStopAtLevel") || a.contains("TieredCompilation")
                    || a.startsWith("-XX:CompilationMode") || a.equals("-Xint")
                    || a.equals("-Xcomp") || a.contains("CodeHeapSize=") || a.startsWith("@")
                    || a.startsWith("-XX:Flags=") || a.startsWith("-XX:VMOptionsFile=")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCodeCacheSize(List<String> args) {
        for (String a : args) {
            if (a.startsWith("-XX:ReservedCodeCacheSize") || a.startsWith("-Xmaxjitcodesize")) return true;
        }
        return false;
    }

    /** Flags that pick the collector; {@code -XX:+UseAdaptiveSizePolicyWithSystemGC} and the like only tune one. */
    private static final java.util.Set<String> GC_FLAGS = java.util.Set.of(
            "-XX:+UseSerialGC", "-XX:+UseParallelGC", "-XX:+UseParallelOldGC", "-XX:+UseG1GC", "-XX:+UseZGC",
            "-XX:+UseShenandoahGC", "-XX:+UseEpsilonGC", "-XX:+UseConcMarkSweepGC");

    /** {@code -XX:+UseG1GC}, {@code -XX:+UseSerialGC} and the like: picks the collector. */
    static boolean isGcFlag(String arg) {
        return GC_FLAGS.contains(arg);
    }

    private static String initialHeap(String maxHeap) {
        long max = AxiomRunner.parseMemorySize(maxHeap);
        long mb = max <= 0L ? 64L : Math.max(16L, Math.min(64L, max / (1024L * 1024L)));
        return mb + "m";
    }

    private static boolean usableTmpDir(Path dir) {
        try {
            Files.createDirectories(dir);
            return Files.isWritable(dir);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * The java binary for a row: the one the Gradle task launches (its toolchain) when the
     * manifest names it and it can run the worker classes, otherwise this JVM's.
     */
    String javaFor(AxiomRunner.ModuleClasspath row) {
        String wanted = row.launch().javaExecutable();
        if (wanted == null || wanted.isBlank()) return defaultJava;
        return javaByExecutable.computeIfAbsent(wanted, exe -> {
            Path bin = Path.of(exe);
            if (!Files.isRegularFile(bin) || !Files.isExecutable(bin)) {
                System.err.printf("[axiom-runner] %s cannot be run on this machine: its tests run on %s instead%n",
                        exe, defaultJava);
                return defaultJava;
            }
            int feature = javaFeatureVersion(bin);
            // The worker classes are compiled for Java 17
            if (feature > 0 && feature < 17) {
                System.err.printf(
                        "[axiom-runner] %s is Java %d, older than the 17 the worker needs: its tests run on %s instead%n",
                        exe, feature, defaultJava);
                return defaultJava;
            }
            return exe;
        });
    }

    void prepare(List<AxiomRunner.ModuleClasspath> rows) {
        if (prewarm != null) prewarm.restrict(rows);
    }

    void afterRun(List<AxiomRunner.ModuleClasspath> rows, boolean success) {
        if (prewarm == null) return;
        if (success) prewarm.fill(rows);
        else prewarm.clear();
    }

    void invalidate() {
        if (prewarm != null) prewarm.clear();
    }

    /** Feature version from {@code <java home>/release}, or -1 if it cannot be read. */
    static int javaFeatureVersion(Path javaBinary) {
        try {
            Path home = javaBinary.toRealPath().getParent().getParent();
            for (String line : Files.readAllLines(home.resolve("release"), StandardCharsets.UTF_8)) {
                if (line.startsWith("JAVA_VERSION=")) {
                    String v = line.substring("JAVA_VERSION=".length()).replace("\"", "").trim();
                    if (v.startsWith("1.")) v = v.substring(2);
                    int end = 0;
                    while (end < v.length() && Character.isDigit(v.charAt(end))) end++;
                    return end == 0 ? -1 : Integer.parseInt(v.substring(0, end));
                }
            }
        } catch (IOException | RuntimeException e) {
            // unknown
        }
        return -1;
    }

    /** One argument per line, quoted per the JDK's {@code @argfile} rules. */
    static String argFileContent(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (String a : args) {
            sb.append('"');
            for (int i = 0; i < a.length(); i++) {
                char c = a.charAt(i);
                switch (c) {
                    case '\\' -> sb.append("\\\\");
                    case '"' -> sb.append("\\\"");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    case '\f' -> sb.append("\\f");
                    default -> sb.append(c);
                }
            }
            sb.append("\"\n");
        }
        return sb.toString();
    }

    /**
     * The arguments in a JDK {@code @argfile}, split as the java launcher splits them (compared with
     * JDK 21 on random files). White space separates them, {@code #} starts a comment, and quotes keep
     * both. Only inside quotes a backslash escapes, or at the end of a line continues it on the next.
     * A line end closes a quote that was left open.
     */
    static List<String> parseArgFile(String text) {
        List<String> out = new ArrayList<>();
        // The current argument up to its last quote or escape, and after it: a '#' drops only the second part
        StringBuilder arg = new StringBuilder();
        StringBuilder rest = new StringBuilder();
        boolean inArg = false;
        char quote = 0;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' || (quote == 0 && (c == ' ' || c == '\t' || c == '\f'))) {
                if (inArg) {
                    out.add(arg.append(rest).toString());
                    arg.setLength(0);
                    rest.setLength(0);
                }
                inArg = false;
                quote = 0;
            } else if (quote == 0 && c == '#') {
                while (i + 1 < n && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\r') i++;
                rest.setLength(0);
                inArg = false;
            } else if (quote == 0 ? c == '"' || c == '\'' : c == quote) {
                arg.append(rest);
                rest.setLength(0);
                inArg = true;
                quote = quote == 0 ? c : 0;
            } else if (quote != 0 && c == '\\') {
                arg.append(rest);
                rest.setLength(0);
                c = ++i < n ? text.charAt(i) : '\n';
                if (c == '\n' || c == '\r') {
                    while (i + 1 < n && " \t\f\n\r".indexOf(text.charAt(i + 1)) >= 0) i++;
                    inArg = i + 1 < n;
                } else {
                    arg.append(switch (c) {
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'f' -> '\f';
                        default -> c;
                    });
                }
            } else {
                rest.append(c);
                inArg = true;
            }
        }
        if (inArg && arg.append(rest).length() > 0) out.add(arg.toString());
        return out;
    }

    /** What a worker JVM is started for; it decides the collector and the initial heap. */
    enum Kind {
        /** One of many workers that run chunks of a task's classes. */
        NORMAL,
        /** One class alone with the heavy heap (ArchUnit, or a class that killed a normal worker). */
        HEAVY
    }

    /** Starts a worker for {@code row} with the given max heap. */
    Worker start(AxiomRunner.ModuleClasspath row, String heap, Kind kind) throws IOException {
        if (prewarm != null && kind == Kind.NORMAL) {
            Worker ready = prewarm.take(row, heap);
            if (ready != null) {
                if (trace) System.err.println("[axiom-trace] prewarmed worker " + ready.id + " for " + row.key());
                ready.assigned();
                return ready;
            }
        }
        return launch(row, heap, kind, false);
    }

    Worker launch(AxiomRunner.ModuleClasspath row, String heap, Kind kind, boolean warm) throws IOException {
        int id = workerIds.incrementAndGet();
        List<String> command = new ArrayList<>(List.of(javaFor(row)));
        List<String> args = new ArrayList<>();
        // An argument file that is still here goes on the command line, where the launcher reads it or names it in its error
        for (String a : jvmArgs(row, heap, id, kind)) (a.startsWith("@") ? command : args).add(a);
        if (options.xml() != null) args.add("-Daxiom.worker.xml=true");
        args.add("-cp");
        args.add(String.join(File.pathSeparator, row.rawEntries()) + File.pathSeparator + workerClasses());
        args.add("dev.axiom.runner.AxiomWorkerMain");
        if (warm) args.add("--prewarm");
        // The classpath of an Android module is far longer than a command line may be. `axiom phase`
        // tells a worker JVM from other processes by this path (axiom-run-*/worker-*.args)
        Path argFile = runDir().resolve("worker-" + id + ".args");
        Files.writeString(argFile, argFileContent(args), StandardCharsets.UTF_8);

        command.add("@" + argFile);
        ProcessBuilder pb = new ProcessBuilder(command);
        Path cwd = processDir(row);
        if (cwd != null) pb.directory(cwd.toFile());
        // The environment is inherited as it is, as a Gradle test worker inherits the daemon's,
        // plus any task-configured overrides verified against Launch.envOverridesHash().
        Map<String, String> env = pb.environment();
        if (row.launch().envOverridesHash() != null && !row.launch().envOverridesHash().isBlank()) {
            AxiomRunner.EnvOverrides ov = row.envOverrides();
            if (ov == null || ov.missing()) {
                throw new IOException("Task " + row.key() + " requires environment overrides (envOverridesHash="
                        + row.launch().envOverridesHash()
                        + "), but the <manifest>.env sidecar is missing or out of sync; re-export the manifest with axiomExportClasspath.");
            }
            for (String k : ov.unset()) env.remove(k);
            env.putAll(ov.set());
        }
        // glibc keeps one malloc arena per thread and never gives them back; two is the usual
        // cap for JVMs in containers and costs nothing measurable
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) {
            env.putIfAbsent("MALLOC_ARENA_MAX", "2");
        }
        if (trace) {
            System.err.printf("[axiom-trace] start worker %d for %s: %s (cwd %s)%n",
                    id, row.key(), String.join(" ", command), pb.directory() == null ? "inherited" : pb.directory());
        }
        Worker worker = new Worker(id, row.key(), heap, kind, pb.start(), argFile, stats);
        if (!warm) worker.assigned();
        return worker;
    }

    /**
     * Counts the worker JVMs a launcher starts and what they cost. A launcher can serve several
     * runs (the daemon): a run takes a {@link #snapshot} before and after and keeps the difference.
     */
    static final class JvmStats {
        private final AtomicInteger normal = new AtomicInteger();
        private final AtomicInteger heavy = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicLong aliveNanos = new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong cpuNanos = new java.util.concurrent.atomic.AtomicLong();
        private final AtomicInteger cpuKnown = new AtomicInteger();

        void started(Kind kind) {
            (kind == Kind.HEAVY ? heavy : normal).incrementAndGet();
        }

        /** @param cpu the JVM's CPU time, or -1 if it could not be read (it was already gone) */
        void ended(long alive, long cpu) {
            aliveNanos.addAndGet(Math.max(0L, alive));
            if (cpu >= 0L) {
                cpuNanos.addAndGet(cpu);
                cpuKnown.incrementAndGet();
            }
        }

        Snapshot snapshot() {
            return new Snapshot(normal.get(), heavy.get(), aliveNanos.get(), cpuNanos.get(), cpuKnown.get());
        }

        /** @param cpuNanos CPU time of the JVMs it could be read for; -1 after {@link #minus} if for none */
        record Snapshot(int normal, int heavy, long aliveNanos, long cpuNanos, int cpuKnown) {
            Snapshot minus(Snapshot earlier) {
                int known = cpuKnown - earlier.cpuKnown;
                return new Snapshot(
                        normal - earlier.normal, heavy - earlier.heavy, aliveNanos - earlier.aliveNanos,
                        known > 0 ? cpuNanos - earlier.cpuNanos : -1L, known);
            }
        }
    }

    /** A live worker JVM and the pipes to it. */
    static final class Worker {
        final int id;
        final String rowKey;
        final String heap;
        final Kind kind;
        final Process proc;
        private final Path argFile;
        private final BufferedWriter to;
        private final BufferedReader from;
        private final byte[] lastOutput = new byte[LAST_OUTPUT_BYTES];
        private long outputBytes;
        private final Thread drain;
        private final JvmStats stats;
        private long startNanos;
        private boolean ended;
        /** Chunks this JVM has finished: a class that fails in a JVM that ran others first may be a victim of them. */
        int chunksDone;
        /** Set before the coordinator kills the worker itself (memory pressure): its chunk is not a crash. */
        volatile boolean preempted;
        /** When the chunk it is running was sent, or 0 while idle. */
        volatile long chunkStartNanos;

        Worker(int id, String rowKey, String heap, Kind kind, Process proc, Path argFile, JvmStats stats) {
            this.stats = stats;
            this.id = id;
            this.rowKey = rowKey;
            this.heap = heap;
            this.kind = kind;
            this.proc = proc;
            this.argFile = argFile;
            this.to = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
            this.from = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            // Test output is not kept, but its tail says why a JVM died or never started
            drain = new Thread(this::drainStderr, "axiom-worker-" + id + "-stderr");
            drain.setDaemon(true);
            drain.start();
        }

        /** Account a prewarmed JVM to the run that used it, excluding the time spent idle. */
        void assigned() {
            startNanos = System.nanoTime();
            stats.started(kind);
        }

        private void drainStderr() {
            byte[] buf = new byte[8192];
            try (InputStream err = proc.getErrorStream()) {
                int n;
                while ((n = err.read(buf)) > 0) {
                    synchronized (lastOutput) {
                        for (int i = 0; i < n; i++) {
                            lastOutput[(int) (outputBytes++ % LAST_OUTPUT_BYTES)] = buf[i];
                        }
                    }
                }
            } catch (IOException ignored) {
                // the worker is gone
            }
        }

        /**
         * The last lines the worker wrote, for the message about a JVM that died. Its stdout can
         * close before the stderr pump has read the JVM's last words (Linux shows this for a JVM
         * that fails to start), so a worker that has exited gets a moment to finish the pump.
         */
        String lastOutput(int maxLines) {
            try {
                if (proc.waitFor(2, TimeUnit.SECONDS)) drain.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] copy;
            synchronized (lastOutput) {
                int len = (int) Math.min(outputBytes, LAST_OUTPUT_BYTES);
                copy = new byte[len];
                long start = outputBytes - len;
                for (int i = 0; i < len; i++) {
                    copy[i] = lastOutput[(int) ((start + i) % LAST_OUTPUT_BYTES)];
                }
            }
            String[] lines = new String(copy, StandardCharsets.UTF_8).split("\\R");
            List<String> tail = new ArrayList<>();
            for (int i = lines.length - 1; i >= 0 && tail.size() < maxLines; i--) {
                if (!lines[i].isBlank()) tail.add(0, lines[i].strip());
            }
            return String.join(" | ", tail);
        }

        boolean isAlive() {
            return proc.isAlive();
        }

        /**
         * Sends one chunk and waits for the reply; null if the worker died first. A heavy
         * worker is also asked to follow its peak heap, which costs a little on every GC.
         */
        String run(List<String> testIds) {
            chunkStartNanos = System.nanoTime();
            try {
                to.write("RUN_CHUNK\t" + AxiomWorkerMain.b64(String.join("\n", testIds))
                        + (kind == Kind.HEAVY ? "\t" + AxiomWorkerMain.WANT_PEAK_HEAP : "") + "\n");
                to.flush();
                String line;
                while ((line = from.readLine()) != null) {
                    if (line.startsWith(AxiomWorkerMain.PROTO_PREFIX)) {
                        chunksDone++;
                        return line.substring(AxiomWorkerMain.PROTO_PREFIX.length());
                    }
                }
            } catch (IOException workerGone) {
                // Broken pipe: same as a worker that exited without replying
            } finally {
                chunkStartNanos = 0L;
            }
            return null;
        }

        /** Reports what this JVM cost, once. Its CPU time can only be read while it is alive. */
        private synchronized void reportEnd() {
            if (ended || startNanos == 0) return;
            ended = true;
            long cpu = -1L;
            try {
                if (proc.isAlive()) {
                    cpu = proc.toHandle().info().totalCpuDuration().map(java.time.Duration::toNanos).orElse(-1L);
                }
            } catch (RuntimeException e) {
                // not available on this platform
            }
            stats.ended(System.nanoTime() - startNanos, cpu);
        }

        /** Asks the worker to exit and makes sure it does. */
        void stop() {
            reportEnd();
            try {
                to.write("QUIT\n");
                to.flush();
                to.close();
                if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (IOException | RuntimeException e) {
                proc.destroyForcibly();
            } catch (InterruptedException e) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
            } finally {
                try {
                    to.close();
                } catch (IOException ignored) {
                }
                try {
                    from.close();
                } catch (IOException ignored) {
                }
            }
            try {
                Files.deleteIfExists(argFile);
            } catch (IOException ignored) {
            }
        }

        /** Kills the JVM now. The thread that waits for its reply sees it as gone. */
        void kill() {
            proc.destroyForcibly();
        }
    }

    @Override
    public void close() {
        if (prewarm != null) prewarm.close();
        if (runDir == null) return;
        try (var stream = Files.walk(runDir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
        runDir = null;
        workerClasses = null;
    }
}
