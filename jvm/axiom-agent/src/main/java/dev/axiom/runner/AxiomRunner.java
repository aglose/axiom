package dev.axiom.runner;

import dev.axiom.cli.AxiomMain;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct Parallel JVM Test Runner ({@code axiom-runner}).
 *
 * <p>v0.3.0 2-tier architecture:
 * <ul>
 *   <li><b>Tier 1 (In-process warm pool / {@link AxiomDaemon}):</b> For small PR selections
 *       ({@code <= 2} pure-JVM modules and {@code <= 25} test classes), runs directly in-process
 *       for sub-100 ms warm / ~335 ms Leyden AOT latency with a bounded per-worker LRU
 *       {@code URLClassLoader} cache (max 2 live loaders per thread).</li>
 *   <li><b>Tier 2 (Parallel forked worker JVM pool):</b> For multi-module, Robolectric, or large
 *       test suites, spawns {@code min(threads, chunks)} persistent {@link AxiomWorkerMain} JVMs
 *       that run 100% in parallel with independent {@code System.getProperties()}, {@code user.dir},
 *       single active {@code URLClassLoader} closed after every chunk, and automatic worker
 *       recycling every 12 chunks — eliminating both global {@code SYSPROP_LOCK} serialization and
 *       HotSpot JIT Code Cache exhaustion across 300+ modules / 30,000+ tests.</li>
 *   <li><b>Full Framework Support:</b> Dispatches JUnit 4 / Robolectric 4.x via {@code JUnitCore}
 *       and JUnit 5 / ArchUnit ({@code @ArchTest} fields) / JUnit Platform {@code [engine:...]}
 *       unique IDs via {@code org.junit.platform.launcher.core.LauncherFactory}.</li>
 * </ul>
 */
public final class AxiomRunner {

    private static final Object SYSPROP_LOCK = new Object();
    private static final int MAX_LIVE_LOADERS_PER_THREAD = 2;
    private static final int FORK_CHUNK_MAX_CLASSES = 20;
    private static final int WORKER_RECYCLE_AFTER_MODULES = 12;
    private static final int CHUNKS_PER_WORKER = 8;
    private static final long MIN_CHUNK_US = 250_000L;
    private static final Pattern UNIQUE_ID_CLASS = Pattern.compile("\\[(?:runner|class):([^\\]]+)\\]");
    /** A comma, when it is followed by the start of another test id. */
    private static final Pattern TEST_ID_SEPARATOR = Pattern.compile(",(?=\\s*(?:[\\w$.]+#|\\[engine:))");
    /** {@code -Daxiom.runner.trace=true}: one stderr line per finished chunk (when, how long, which module). */
    private static final boolean TRACE = Boolean.getBoolean("axiom.runner.trace");
    private static final String DEFAULT_WORKER_HEAP = "2g";
    /** Smallest heap the automatic sizing will give a worker before it starts fewer workers instead. */
    private static final String MIN_AUTO_WORKER_HEAP = "1g";
    private static final int WORKER_MEMORY_BUDGET_PERCENT = 90;
    private static final long GIB = 1024L * 1024L * 1024L;
    /** Metaspace, code cache, thread stacks and native memory budgeted per worker on top of its heap. */
    private static final long WORKER_NON_HEAP_BYTES = GIB / 2L;

    private AxiomRunner() {}

    public record ModuleClasspath(
            String moduleId,
            String taskName,
            Path moduleDir,
            List<URL> urls,
            List<String> rawEntries,
            Map<String, String> systemProperties) {
        public ModuleClasspath(String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, Map.of());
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

    public record RunSummary(
            int totalRequested,
            int passed,
            int failed,
            long setupMs,
            long execMs,
            long totalMs,
            List<String> failures) {}

    /** Parses either {@code fqcn#method} or a JUnit Platform unique ID ({@code [engine:...]}). */
    public static TestSpec parseTestSpec(String rawId, long estimatedUs) {
        if (rawId == null || rawId.isBlank()) return null;
        if (rawId.startsWith("[engine:")) {
            Matcher m = UNIQUE_ID_CLASS.matcher(rawId);
            if (!m.find()) return null;
            String cls = m.group(1);
            return new TestSpec(cls, "", rawId, estimatedUs);
        }
        int hash = rawId.indexOf('#');
        if (hash <= 0 || hash >= rawId.length() - 1) return null;
        return new TestSpec(rawId.substring(0, hash), rawId.substring(hash + 1), null, estimatedUs);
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

    /** How many forked workers to start and the max heap each gets. */
    public record WorkerSizing(int workers, String heap, String reason) {}

    /**
     * Sizes the forked worker pool for speed first: one worker per CPU, and the heap is what gives
     * way when memory is short.
     *
     * <p>All workers together may use {@value #WORKER_MEMORY_BUDGET_PERCENT}% of the memory that is
     * available right now; each is budgeted its max heap plus {@code WORKER_NON_HEAP_BYTES}.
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
     * @param availableBytes memory available to new processes, or {@code <= 0} if unknown
     */
    public static WorkerSizing sizeWorkers(int cpus, long availableBytes, Integer explicitThreads, String explicitHeap) {
        int workers = Math.max(1, explicitThreads != null ? explicitThreads : cpus);
        String heap = explicitHeap != null ? explicitHeap : DEFAULT_WORKER_HEAP;
        long heapBytes = parseMemorySize(heap);
        if (availableBytes <= 0L || heapBytes <= 0L || (explicitThreads != null && explicitHeap != null)) {
            return new WorkerSizing(workers, heap, availableBytes <= 0L ? "available memory unknown" : "as requested");
        }
        long budget = (long) (availableBytes * (WORKER_MEMORY_BUDGET_PERCENT / 100.0));
        String avail = String.format(java.util.Locale.ROOT, "%.1f GiB available", availableBytes / (double) GIB);
        if (explicitHeap != null) {
            int fit = (int) Math.max(1L, Math.min(workers, budget / (heapBytes + WORKER_NON_HEAP_BYTES)));
            return new WorkerSizing(fit, heap, fit < workers ? "worker count limited by memory, " + avail : avail);
        }
        long floor = parseMemorySize(MIN_AUTO_WORKER_HEAP);
        long perWorkerHeap = budget / workers - WORKER_NON_HEAP_BYTES;
        if (perWorkerHeap >= heapBytes) {
            return new WorkerSizing(workers, heap, avail);
        }
        if (perWorkerHeap >= floor || explicitThreads != null) {
            long mb = Math.max(floor, perWorkerHeap) / (1024L * 1024L) / 64L * 64L;
            return new WorkerSizing(workers, mb + "m", "heap reduced to keep every worker, " + avail);
        }
        int fit = (int) Math.max(1L, Math.min(workers, budget / (floor + WORKER_NON_HEAP_BYTES)));
        return new WorkerSizing(fit, MIN_AUTO_WORKER_HEAP, "worker count limited by memory, " + avail);
    }

    /** Max heap given to each forked worker ({@code -Daxiom.worker.xmx}, default {@code 2g}). */
    public static String workerHeap() {
        return System.getProperty("axiom.worker.xmx", DEFAULT_WORKER_HEAP);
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

    public static Map<String, ModuleClasspath> readManifest(Path manifestFile) throws IOException {
        Map<String, ModuleClasspath> map = new LinkedHashMap<>();
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", 5);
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
            if (!raw.isEmpty()) {
                map.put(mod, new ModuleClasspath(mod, task, modDir, urls, raw, sysProps));
            }
        }
        return map;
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

    /** Public helper for CLI (`axiom select --manifest ... --gradle-filter-out ...`) to map test classes to modules. */
    public static Map<String, String> indexClassesToModules(Map<String, ModuleClasspath> classpaths) {
        ConcurrentHashMap<String, String> map = new ConcurrentHashMap<>();
        classpaths.values().parallelStream().forEach(mcp -> {
            for (String entry : mcp.rawEntries()) {
                File dir = new File(entry);
                if (!dir.isDirectory()) continue;
                if (!entry.contains("Test") && !entry.contains("/test/") && !entry.endsWith("/test")) continue;
                Path root = dir.toPath();
                try (var stream = Files.walk(root)) {
                    stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                        String rel = root.relativize(p).toString();
                        String fqcn = rel.substring(0, rel.length() - 6).replace(File.separatorChar, '.');
                        if (!fqcn.contains("$")) {
                            map.putIfAbsent(fqcn, mcp.moduleId());
                        }
                    });
                } catch (IOException ignored) {
                }
            }
        });
        return map;
    }

    public static WarmPool createWarmPool(Path manifestFile, Path goldenFile, int threads) throws IOException {
        return new WarmPool(manifestFile, goldenFile, threads);
    }

    public static RunSummary run(
            Path manifestFile,
            List<String> testIds,
            Path goldenFile,
            int threads) throws Exception {
        long t0 = System.nanoTime();
        try (WarmPool pool = createWarmPool(manifestFile, goldenFile, threads)) {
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
                    inner.failures());
        }
    }

    /** A unit of work for one forked worker: tests of one module, whole classes only. */
    record ModuleChunk(String moduleId, List<TestSpec> specs, long totalUs, int attempt) {}

    /**
     * Cuts each module's tests into chunks of whole classes, balanced by estimated run time.
     *
     * <p>A chunk is closed once it reaches the target time (total time / workers /
     * {@value #CHUNKS_PER_WORKER}, at least {@value #MIN_CHUNK_US} us) or
     * {@value #FORK_CHUNK_MAX_CLASSES} classes. Slow classes therefore get a chunk each and can
     * run on different workers, while fast classes are batched. Cutting by class count alone puts
     * a module's 20 slowest classes into one chunk, and that one chunk then sets the wall time of
     * the whole run.
     */
    static List<ModuleChunk> planChunks(Map<String, List<TestSpec>> byModule, int workers) {
        long totalUs = 0L;
        for (List<TestSpec> specs : byModule.values()) {
            for (TestSpec s : specs) totalUs += s.estimatedUs();
        }
        long targetUs = Math.max(MIN_CHUNK_US, totalUs / Math.max(1, workers) / CHUNKS_PER_WORKER);

        List<ModuleChunk> chunks = new ArrayList<>();
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            Map<String, List<TestSpec>> byClass = new LinkedHashMap<>();
            Map<String, Long> classUs = new HashMap<>();
            for (TestSpec s : e.getValue()) {
                byClass.computeIfAbsent(s.className(), k -> new ArrayList<>()).add(s);
                classUs.merge(s.className(), s.estimatedUs(), Long::sum);
            }
            List<String> classes = new ArrayList<>(byClass.keySet());
            classes.sort((x, y) -> Long.compare(classUs.get(y), classUs.get(x)));

            List<TestSpec> current = new ArrayList<>();
            long currentUs = 0L;
            int currentClasses = 0;
            for (String cls : classes) {
                current.addAll(byClass.get(cls));
                currentUs += classUs.get(cls);
                currentClasses++;
                if (currentUs >= targetUs || currentClasses >= FORK_CHUNK_MAX_CLASSES) {
                    chunks.add(new ModuleChunk(e.getKey(), current, currentUs, 0));
                    current = new ArrayList<>();
                    currentUs = 0L;
                    currentClasses = 0;
                }
            }
            if (!current.isEmpty()) {
                chunks.add(new ModuleChunk(e.getKey(), current, currentUs, 0));
            }
        }
        return chunks;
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
    }

    /** Persistent warm execution pool supporting both fast in-process and scalable forked execution. */
    public static final class WarmPool implements Closeable {
        private final Path manifestFile;
        private final Map<String, ModuleClasspath> classpaths;
        private final Map<String, Long> durations = new HashMap<>();
        private final List<String> allGoldenTests = new ArrayList<>();
        private final Map<String, String> classToModule;
        private final int threads;
        private final ExecutorService executor;
        private final List<URLClassLoader> allLoaders = Collections.synchronizedList(new ArrayList<>());
        private volatile ThreadLocal<LinkedHashMap<String, URLClassLoader>> workerLoaders =
                ThreadLocal.withInitial(WarmPool::newLruLoaderMap);

        WarmPool(Path manifestFile, Path goldenFile, int threads) throws IOException {
            this.manifestFile = manifestFile;
            this.classpaths = readManifest(manifestFile);
            if (goldenFile != null && Files.isRegularFile(goldenFile)) {
                AxiomMain.GoldenStore golden = AxiomMain.readGolden(goldenFile);
                for (AxiomMain.WitnessRecord r : golden.tests().values()) {
                    durations.put(r.testId(), r.durationUs());
                    allGoldenTests.add(r.testId());
                }
            }
            this.classToModule = indexClassesToModules(classpaths);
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
            List<String> unmatched = new ArrayList<>();
            for (String rawId : testIds) {
                TestSpec spec = parseTestSpec(rawId, durations.getOrDefault(rawId, 1_000L));
                String mod = spec == null ? null : classToModule.get(spec.className());
                if (mod == null && spec != null && spec.className().indexOf('$') > 0) {
                    // Nested test classes (JUnit 4 Enclosed, Jupiter @Nested) live with their outer class
                    mod = classToModule.get(spec.className().substring(0, spec.className().indexOf('$')));
                }
                if (mod == null) {
                    unmatched.add(rawId);
                    continue;
                }
                byModule.computeIfAbsent(mod, k -> new ArrayList<>()).add(spec);
                matchedCount++;
            }
            if (!unmatched.isEmpty() && matchedCount > 0) {
                // Not a failure (a deleted test stays in the golden store until the next snapshot),
                // but never silent: these ids were requested and did NOT run.
                System.err.printf(
                        "[axiom-runner] WARNING: %d of %d requested tests are on no module classpath and were NOT run, e.g. %s%n",
                        unmatched.size(), testIds.size(), unmatched.subList(0, Math.min(3, unmatched.size())));
            }

            // Fail closed: never silently exit 0 when tests were requested but 0 matched any classpath!
            if (matchedCount == 0) {
                throw new IllegalStateException(
                        "[axiom-runner] ERROR: 0 of " + testIds.size()
                                + " requested tests matched any module classpath in " + manifestFile
                                + " (indexed " + classToModule.size() + " classes across " + classpaths.size()
                                + " modules). Verify that axiom-export produced non-empty classpaths.");
            }

            int totalClasses = 0;
            boolean hasSysProps = false;
            for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
                Set<String> clsSet = new LinkedHashSet<>();
                for (TestSpec s : e.getValue()) clsSet.add(s.className());
                totalClasses += clsSet.size();
                ModuleClasspath mcp = classpaths.get(e.getKey());
                if (mcp != null && !mcp.systemProperties().isEmpty()) {
                    hasSysProps = true;
                }
            }

            boolean forceInProcess = Boolean.getBoolean("axiom.runner.inprocess");
            boolean forceForked = Boolean.getBoolean("axiom.runner.forked");
            boolean useForkedPool = !forceInProcess
                    && (forceForked || byModule.size() > 2 || totalClasses > 25 || (hasSysProps && threads > 1));

            if (useForkedPool) {
                return executeWithForkedWorkers(byModule, testIds.size(), tStart);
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
            AtomicInteger cwdRetries = new AtomicInteger();
            List<String> failures = Collections.synchronizedList(new ArrayList<>());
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
                    executeClassBatchInProcess(cl, mcp, batch.className(), batch.specs(), passedCount, failedCount, failures);
                    return null;
                });
            }

            List<Future<Void>> futures = executor.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }

            long execMs = (System.nanoTime() - tStart) / 1_000_000L;
            return new RunSummary(totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs, failures);
        }

        /**
         * Parallel forked worker JVM execution. Tests are cut into time-balanced chunks
         * ({@link #planChunks}) and handed out by a {@link ChunkScheduler} that keeps each worker
         * on the module it already has loaded. A worker JVM is replaced after
         * {@value #WORKER_RECYCLE_AFTER_MODULES} modules (never in the middle of one), and a chunk
         * whose worker dies is retried once, class by class, on a fresh worker.
         */
        private RunSummary executeWithForkedWorkers(
                Map<String, List<TestSpec>> byModule, int totalRequested, long tStart) throws Exception {
            List<ModuleChunk> chunks = planChunks(byModule, this.threads);
            ChunkScheduler scheduler = new ChunkScheduler(chunks);
            int workerCount = Math.min(this.threads, Math.max(1, chunks.size()));
            AtomicInteger passedCount = new AtomicInteger();
            AtomicInteger failedCount = new AtomicInteger();
            AtomicInteger cwdRetries = new AtomicInteger();
            List<String> failures = Collections.synchronizedList(new ArrayList<>());

            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String agentCp = System.getProperty("java.class.path");

            List<Callable<Void>> workers = new ArrayList<>(workerCount);
            for (int w = 0; w < workerCount; w++) {
                workers.add(() -> {
                    Process proc = null;
                    BufferedWriter toWorker = null;
                    BufferedReader fromWorker = null;
                    String loadedModule = null;
                    int modulesLoaded = 0;
                    try {
                        ModuleChunk chunk;
                        while ((chunk = scheduler.next(loadedModule)) != null) {
                            ModuleClasspath mcp = classpaths.get(chunk.moduleId());
                            if (mcp == null) continue;

                            boolean switchingModule = !chunk.moduleId().equals(loadedModule);
                            if (proc == null || !proc.isAlive()
                                    || (switchingModule && modulesLoaded >= WORKER_RECYCLE_AFTER_MODULES)) {
                                stopWorker(proc, toWorker);
                                proc = startWorkerProcess(javaBin, agentCp);
                                toWorker = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                                fromWorker = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
                                modulesLoaded = 0;
                                switchingModule = true;
                            }
                            if (switchingModule) modulesLoaded++;
                            loadedModule = chunk.moduleId();

                            String modDirB64 = AxiomWorkerMain.b64(mcp.moduleDir() != null ? mcp.moduleDir().toString() : "");
                            String propsB64 = encodeSystemProperties(mcp.systemProperties());
                            String cpB64 = AxiomWorkerMain.b64(String.join(File.pathSeparator, mcp.rawEntries()));
                            StringBuilder testsPayload = new StringBuilder();
                            for (TestSpec s : chunk.specs()) {
                                if (testsPayload.length() > 0) testsPayload.append('\n');
                                testsPayload.append(s.id());
                            }
                            String testsB64 = AxiomWorkerMain.b64(testsPayload.toString());

                            long chunkStart = System.nanoTime();
                            String reply = null;
                            try {
                                toWorker.write("RUN_CHUNK\t" + chunk.moduleId() + "\t" + modDirB64 + "\t"
                                        + propsB64 + "\t" + cpB64 + "\t" + testsB64 + "\n");
                                toWorker.flush();
                                String line;
                                while ((line = fromWorker.readLine()) != null) {
                                    if (line.startsWith(AxiomWorkerMain.PROTO_PREFIX)) {
                                        reply = line;
                                        break;
                                    }
                                }
                            } catch (IOException workerGone) {
                                // Broken pipe: same as a worker that exited without replying
                            }
                            if (reply == null) {
                                // The worker JVM died mid-chunk (OOM, System.exit, native crash). That is
                                // not a test result: retry once on a fresh JVM, one class per chunk, so
                                // only a class that kills its worker twice is reported as failed.
                                stopWorker(proc, toWorker);
                                proc = null;
                                if (chunk.attempt() == 0) {
                                    System.err.printf(
                                            "[axiom-runner] Worker JVM died on %s (%d tests); retrying on a fresh worker%n",
                                            chunk.moduleId(), chunk.specs().size());
                                    scheduler.requeue(splitByClass(chunk));
                                } else {
                                    failedCount.addAndGet(chunk.specs().size());
                                    failures.add(chunk.moduleId() + " -> forked worker terminated unexpectedly twice on "
                                            + chunk.specs().get(0).className() + " (" + chunk.specs().size() + " tests)");
                                }
                                continue;
                            }
                            if (TRACE) {
                                System.err.printf("[axiom-trace] t=%6d ms | chunk %6d ms | %-28s | %4d tests | est %6d ms%n",
                                        (System.nanoTime() - tStart) / 1_000_000L,
                                        (System.nanoTime() - chunkStart) / 1_000_000L,
                                        chunk.moduleId(), chunk.specs().size(), chunk.totalUs() / 1_000L);
                            }
                            String[] rp = reply.split("\t", 4);
                            int chunkPassed = Integer.parseInt(rp[1]);
                            int chunkFailed = Integer.parseInt(rp[2]);
                            List<String> chunkFailures = new ArrayList<>();
                            if (rp.length >= 4 && !rp[3].isBlank()) {
                                for (String f : AxiomWorkerMain.unb64(rp[3]).split("\n")) {
                                    if (!f.isBlank()) chunkFailures.add(f);
                                }
                            }
                            // Bounded OS-CWD retry (max 10 total, 15s timeout) ONLY for clear relative-path
                            // filesystem errors (never triggers on DI/Robolectric/MockK failures).
                            if (!chunkFailures.isEmpty() && mcp.moduleDir() != null && Files.isDirectory(mcp.moduleDir())) {
                                List<String> remaining = new ArrayList<>();
                                for (String f : chunkFailures) {
                                    String lower = f.toLowerCase();
                                    int sep = f.indexOf(" -> ");
                                    String failedId = sep > 0 ? f.substring(0, sep) : null;
                                    if (failedId != null
                                            && (lower.contains("src/") || lower.contains("nosuchfile") || lower.contains("filenotfound") || lower.contains("has no "))
                                            && cwdRetries.incrementAndGet() <= 10
                                            && retryTestInModuleDir(javaBin, agentCp, mcp, failedId)) {
                                        chunkPassed++;
                                        chunkFailed = Math.max(0, chunkFailed - 1);
                                    } else {
                                        remaining.add(f);
                                    }
                                }
                                chunkFailures = remaining;
                            }
                            passedCount.addAndGet(chunkPassed);
                            failedCount.addAndGet(chunkFailed);
                            failures.addAll(chunkFailures);
                        }
                    } finally {
                        stopWorker(proc, toWorker);
                    }
                    return null;
                });
            }

            List<Future<Void>> futures = executor.invokeAll(workers);
            for (Future<Void> f : futures) {
                f.get();
            }

            long execMs = (System.nanoTime() - tStart) / 1_000_000L;
            return new RunSummary(totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs, failures);
        }

        private static boolean retryTestInModuleDir(
                String javaBin, String agentCp, ModuleClasspath mcp, String testId) {
            Process proc = null;
            try {
                ProcessBuilder pb = new ProcessBuilder(
                        javaBin, "-Xmx1g", "-cp", agentCp, "dev.axiom.runner.AxiomWorkerMain");
                pb.directory(mcp.moduleDir().toFile());
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                proc = pb.start();
                try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                     BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    w.write("RUN_CHUNK\t" + mcp.moduleId() + "\t"
                            + AxiomWorkerMain.b64(mcp.moduleDir().toString()) + "\t"
                            + encodeSystemProperties(mcp.systemProperties()) + "\t"
                            + AxiomWorkerMain.b64(String.join(File.pathSeparator, mcp.rawEntries())) + "\t"
                            + AxiomWorkerMain.b64(testId) + "\nQUIT\n");
                    w.flush();
                    String line;
                    boolean ok = false;
                    while ((line = r.readLine()) != null) {
                        if (line.startsWith(AxiomWorkerMain.PROTO_PREFIX)) {
                            String[] rp = line.split("\t", 4);
                            ok = Integer.parseInt(rp[1]) > 0 && Integer.parseInt(rp[2]) == 0;
                            break;
                        }
                    }
                    if (!proc.waitFor(15, TimeUnit.SECONDS)) {
                        proc.destroyForcibly();
                        return false;
                    }
                    return ok;
                }
            } catch (Throwable ignored) {
                if (proc != null) proc.destroyForcibly();
                return false;
            }
        }

        private static Process startWorkerProcess(String javaBin, String agentCp) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(
                    javaBin,
                    "-Xmx" + workerHeap(),
                    "-XX:ReservedCodeCacheSize=512m",
                    "-XX:+UseCodeCacheFlushing",
                    // Die at once on OOM so the coordinator reports the chunk and starts a fresh
                    // worker, instead of a JVM that spins in GC until the CI runner goes down
                    "-XX:+ExitOnOutOfMemoryError",
                    "-cp", agentCp,
                    "dev.axiom.runner.AxiomWorkerMain");
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            return pb.start();
        }

        private static void stopWorker(Process proc, BufferedWriter toWorker) {
            if (proc == null) return;
            try {
                if (toWorker != null) {
                    toWorker.write("QUIT\n");
                    toWorker.flush();
                }
                if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
                proc.destroyForcibly();
            }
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
        }
    }

    private static void executeClassBatchInProcess(
            URLClassLoader cl,
            ModuleClasspath mcp,
            String className,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) {
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            Class<?> testClass = cl.loadClass(className);
            boolean needsSysPropLock = !mcp.systemProperties().isEmpty() || isRobolectricClass(testClass);
            if (needsSysPropLock) {
                synchronized (SYSPROP_LOCK) {
                    Map<String, String> previous = applySystemProperties(mcp.systemProperties());
                    try {
                        executeLoadedClass(cl, className, specs, passedCount, failedCount, failures);
                    } finally {
                        restoreSystemProperties(previous);
                    }
                }
            } else {
                executeLoadedClass(cl, className, specs, passedCount, failedCount, failures);
            }
        } catch (Throwable t) {
            failedCount.addAndGet(specs.size());
            failures.add(className + " -> " + t);
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    /**
     * Dispatches a single loaded test class using the appropriate engine:
     * <ol>
     *   <li>JUnit Platform {@code LauncherFactory} for {@code [engine:...]} unique IDs,
     *       ArchUnit ({@code @AnalyzeClasses} / {@code @ArchTest} fields), and JUnit 5 suites.</li>
     *   <li>JUnit 4 {@code JUnitCore} for {@code @org.junit.Test} and {@code @RunWith(...)}
     *       (including Robolectric 4.x and {@code AndroidJUnit4}).</li>
     *   <li>Direct JUnit 5 reflection fallback if {@code junit-platform-launcher} is absent.</li>
     * </ol>
     */
    static void executeLoadedClass(
            URLClassLoader cl,
            String className,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) {
        try {
            Class<?> testClass = cl.loadClass(className);
            boolean hasUniqueIds = specs.stream().anyMatch(s -> s.uniqueId() != null);
            boolean isArchUnit = isArchUnitClass(testClass, specs);
            boolean hasJunit4 = hasClass(cl, "org.junit.runner.JUnitCore")
                    && (hasJunit4Tests(testClass) || isRobolectricClass(testClass));
            boolean hasJunitPlatform = hasClass(cl, "org.junit.platform.launcher.core.LauncherFactory");

            if (hasJunitPlatform && (hasUniqueIds || isArchUnit || !hasJunit4)) {
                executeViaJUnitPlatform(cl, testClass, specs, isArchUnit, passedCount, failedCount, failures);
                return;
            }

            if (hasJunit4) {
                executeViaJUnit4(cl, testClass, specs, passedCount, failedCount, failures);
            } else {
                executeJUnit5Direct(testClass, specs, passedCount, failedCount, failures);
            }
        } catch (Throwable t) {
            failedCount.addAndGet(specs.size());
            failures.add(className + " -> " + t);
        }
    }

    /**
     * Runs the requested tests of one JUnit 4 class in a single pass (one runner, one filter,
     * one run) through {@link dev.axiom.runner.junit4.Junit4ClassRun}. Tests are matched by
     * {@code Description.getMethodName()}, the value the witness recorder writes, so names with
     * spaces, commas or parameter text match exactly.
     */
    private static void executeViaJUnit4(
            URLClassLoader cl,
            Class<?> testClass,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) throws Exception {
        String[] names = new String[specs.size()];
        for (int i = 0; i < names.length; i++) names[i] = specs.get(i).methodName();
        String[] results;
        try {
            results = (String[]) junit4ClassRun(cl).invoke(null, testClass, names);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
        for (int i = 0; i < results.length; i++) {
            if (results[i] == null) {
                passedCount.incrementAndGet();
            } else {
                failedCount.incrementAndGet();
                failures.add(specs.get(i).id() + " -> " + results[i]);
            }
        }
    }

    private static final String JUNIT4_HELPER_PACKAGE = "dev.axiom.runner.junit4.";
    /** Last (module loader, helper method) pair used by this thread; a worker has one live module loader. */
    private static final ThreadLocal<Object[]> JUNIT4_HELPER = new ThreadLocal<>();

    private static Method junit4ClassRun(ClassLoader moduleLoader) throws Exception {
        Object[] cached = JUNIT4_HELPER.get();
        if (cached != null && cached[0] == moduleLoader) {
            return (Method) cached[1];
        }
        // Child of the module loader, so the helper links against the module's own JUnit 4
        ClassLoader helperLoader = new ClassLoader(moduleLoader) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(JUNIT4_HELPER_PACKAGE)) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        String resource = "/" + name.replace('.', '/') + ".class";
                        try (var in = AxiomRunner.class.getResourceAsStream(resource)) {
                            if (in == null) throw new ClassNotFoundException(name);
                            byte[] bytes = in.readAllBytes();
                            c = defineClass(name, bytes, 0, bytes.length);
                        } catch (IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        };
        Method run = helperLoader.loadClass(JUNIT4_HELPER_PACKAGE + "Junit4ClassRun")
                .getMethod("run", Class.class, String[].class);
        JUNIT4_HELPER.set(new Object[] {moduleLoader, run});
        return run;
    }

    /** Executes JUnit 5, ArchUnit (@ArchTest fields), and [engine:...] unique IDs via JUnit Platform Launcher. */
    private static void executeViaJUnitPlatform(
            URLClassLoader cl,
            Class<?> testClass,
            List<TestSpec> specs,
            boolean isArchUnit,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) throws Exception {
        // Every reflective call below goes through a PUBLIC type. The objects the launcher hands
        // back (SessionPerRequestLauncher, MutableTestExecutionSummary, its Failure) are
        // package-private classes, so looking methods up on getClass() fails with
        // IllegalAccessException even though the methods themselves are public.
        Class<?> launcherFactoryCls = cl.loadClass("org.junit.platform.launcher.core.LauncherFactory");
        Class<?> launcherIface = cl.loadClass("org.junit.platform.launcher.Launcher");
        Class<?> reqBuilderCls = cl.loadClass("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder");
        Class<?> selectorsCls = cl.loadClass("org.junit.platform.engine.discovery.DiscoverySelectors");
        Class<?> selectorIface = cl.loadClass("org.junit.platform.engine.DiscoverySelector");
        Class<?> summaryListenerCls = cl.loadClass("org.junit.platform.launcher.listeners.SummaryGeneratingListener");
        Class<?> summaryIface = cl.loadClass("org.junit.platform.launcher.listeners.TestExecutionSummary");
        Class<?> failureIface = cl.loadClass("org.junit.platform.launcher.listeners.TestExecutionSummary$Failure");
        Class<?> testIdentifierCls = cl.loadClass("org.junit.platform.launcher.TestIdentifier");
        Class<?> execListenerIface = cl.loadClass("org.junit.platform.launcher.TestExecutionListener");
        Class<?> discoveryReqIface = cl.loadClass("org.junit.platform.launcher.LauncherDiscoveryRequest");

        List<Object> selectors = new ArrayList<>();
        if (isArchUnit) {
            // ArchUnit @ArchTest fields are discovered at the class level by ArchUnitTestEngine
            Method selectClass = selectorsCls.getMethod("selectClass", Class.class);
            selectors.add(selectClass.invoke(null, testClass));
        } else {
            Method selectUniqueId = selectorsCls.getMethod("selectUniqueId", String.class);
            Method selectByName = selectorsCls.getMethod("selectMethod", Class.class, String.class);
            Method selectByMethod = selectorsCls.getMethod("selectMethod", Class.class, Method.class);
            for (TestSpec spec : specs) {
                if (spec.uniqueId() != null) {
                    selectors.add(selectUniqueId.invoke(null, spec.uniqueId()));
                    continue;
                }
                // Recorded ids carry the method name only (MethodSource.getMethodName()), so select
                // the reflected Method: a by-name selector only finds methods without parameters.
                List<Method> named = methodsNamed(testClass, spec.methodName());
                if (named.isEmpty()) {
                    int bracket = spec.methodName().indexOf('[');
                    if (bracket > 0) named = methodsNamed(testClass, spec.methodName().substring(0, bracket));
                }
                if (named.isEmpty()) {
                    selectors.add(selectByName.invoke(null, testClass, spec.methodName()));
                } else {
                    for (Method m : named) selectors.add(selectByMethod.invoke(null, testClass, m));
                }
            }
        }

        Object builder = reqBuilderCls.getMethod("request").invoke(null);
        Object selArray = java.lang.reflect.Array.newInstance(selectorIface, selectors.size());
        for (int i = 0; i < selectors.size(); i++) {
            java.lang.reflect.Array.set(selArray, i, selectors.get(i));
        }
        reqBuilderCls.getMethod("selectors", selArray.getClass()).invoke(builder, selArray);
        Object request = reqBuilderCls.getMethod("build").invoke(builder);

        Object launcher = launcherFactoryCls.getMethod("create").invoke(null);
        Object listener = summaryListenerCls.getDeclaredConstructor().newInstance();
        Object listenerArray = java.lang.reflect.Array.newInstance(execListenerIface, 1);
        java.lang.reflect.Array.set(listenerArray, 0, listener);
        launcherIface.getMethod("execute", discoveryReqIface, listenerArray.getClass())
                .invoke(launcher, request, listenerArray);

        Object summary = summaryListenerCls.getMethod("getSummary").invoke(listener);
        long found = (long) summaryIface.getMethod("getTestsFoundCount").invoke(summary);
        long succeeded = (long) summaryIface.getMethod("getTestsSucceededCount").invoke(summary);
        long failed = (long) summaryIface.getMethod("getTestsFailedCount").invoke(summary);
        // A container that fails (@BeforeAll, class init, engine error) fails no *test*, so count
        // it explicitly; otherwise the run would report 0 failed and exit 0.
        long containersFailed = (long) summaryIface.getMethod("getContainersFailedCount").invoke(summary);
        passedCount.addAndGet((int) succeeded);
        failedCount.addAndGet((int) (failed + containersFailed));
        List<?> failList = (List<?>) summaryIface.getMethod("getFailures").invoke(summary);
        Method getTestIdentifier = failureIface.getMethod("getTestIdentifier");
        Method getException = failureIface.getMethod("getException");
        Method getDisplayName = testIdentifierCls.getMethod("getDisplayName");
        for (Object f : failList) {
            String display = String.valueOf(getDisplayName.invoke(getTestIdentifier.invoke(f)));
            failures.add(testClass.getName() + "#" + display + " -> " + getException.invoke(f));
        }
        if (found == 0L && containersFailed == 0L) {
            // Fail closed: the requested tests were not discovered at all
            failedCount.addAndGet(specs.size());
            failures.add(testClass.getName() + " -> JUnit Platform discovered 0 tests for "
                    + specs.size() + " requested id(s), first: " + specs.get(0).id());
        }
    }

    private static List<Method> methodsNamed(Class<?> testClass, String name) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && !m.isSynthetic() && !m.isBridge()
                        && seen.add(Arrays.toString(m.getParameterTypes()))) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static boolean isArchUnitClass(Class<?> testClass, List<TestSpec> specs) {
        for (var ann : testClass.getAnnotations()) {
            String n = ann.annotationType().getName();
            if (n.contains("archunit")) return true;
        }
        for (Field f : testClass.getDeclaredFields()) {
            for (var ann : f.getAnnotations()) {
                if (ann.annotationType().getName().contains("ArchTest")) return true;
            }
        }
        // Also check if any requested spec name matches a declared field rather than a method
        for (TestSpec s : specs) {
            if (!s.methodName().isEmpty()) {
                try {
                    testClass.getDeclaredField(s.methodName());
                    return true;
                } catch (NoSuchFieldException ignored) {
                }
            }
        }
        return false;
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

    static boolean isRobolectricClass(Class<?> testClass) {
        for (var ann : testClass.getAnnotations()) {
            if ("org.junit.runner.RunWith".equals(ann.annotationType().getName())) {
                try {
                    Object runnerCls = ann.annotationType().getMethod("value").invoke(ann);
                    if (runnerCls instanceof Class<?> rc) {
                        String n = rc.getName();
                        if (n.contains("Robolectric") || n.contains("AndroidJUnit4")) {
                            return true;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    private static boolean hasClass(ClassLoader cl, String name) {
        try {
            cl.loadClass(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean hasJunit4Tests(Class<?> testClass) {
        for (Method m : testClass.getMethods()) {
            for (var ann : m.getAnnotations()) {
                if ("org.junit.Test".equals(ann.annotationType().getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void executeJUnit5Direct(
            Class<?> testClass,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) {
        List<Method> beforeEach = new ArrayList<>();
        List<Method> afterEach = new ArrayList<>();
        for (Method m : testClass.getDeclaredMethods()) {
            for (var ann : m.getAnnotations()) {
                String n = ann.annotationType().getName();
                if ("org.junit.jupiter.api.BeforeEach".equals(n)) { m.setAccessible(true); beforeEach.add(m); }
                if ("org.junit.jupiter.api.AfterEach".equals(n)) { m.setAccessible(true); afterEach.add(m); }
            }
        }
        for (TestSpec spec : specs) {
            try {
                Object inst = testClass.getDeclaredConstructor().newInstance();
                for (Method b : beforeEach) b.invoke(inst);
                try {
                    Method tm = testClass.getDeclaredMethod(spec.methodName());
                    tm.setAccessible(true);
                    tm.invoke(inst);
                } finally {
                    for (Method a : afterEach) a.invoke(inst);
                }
                passedCount.incrementAndGet();
            } catch (Throwable t) {
                failedCount.incrementAndGet();
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                failures.add(spec.id() + " -> " + cause);
            }
        }
    }
}
