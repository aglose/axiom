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
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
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
    private static final int WORKER_RECYCLE_AFTER_CHUNKS = 12;
    private static final Pattern UNIQUE_ID_CLASS = Pattern.compile("\\[(?:runner|class):([^\\]]+)\\]");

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
            for (String rawId : testIds) {
                TestSpec spec = parseTestSpec(rawId, durations.getOrDefault(rawId, 1_000L));
                if (spec == null) continue;
                String mod = classToModule.get(spec.className());
                if (mod == null) continue;
                byModule.computeIfAbsent(mod, k -> new ArrayList<>()).add(spec);
                matchedCount++;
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
         * Parallel forked worker JVM execution: groups tests into balanced module chunks
         * (<= 20 classes per chunk, LPT ordered) and dispatches across persistent worker JVMs
         * with automatic recycling every 12 chunks (zero SYSPROP_LOCK, zero CodeCache exhaustion).
         */
        private RunSummary executeWithForkedWorkers(
                Map<String, List<TestSpec>> byModule, int totalRequested, long tStart) throws Exception {
            record ModuleChunk(String moduleId, List<TestSpec> specs, long totalUs) {}
            List<ModuleChunk> chunks = new ArrayList<>();
            for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
                Map<String, List<TestSpec>> byClass = new LinkedHashMap<>();
                for (TestSpec s : e.getValue()) {
                    byClass.computeIfAbsent(s.className(), k -> new ArrayList<>()).add(s);
                }
                List<Map.Entry<String, List<TestSpec>>> classEntries = new ArrayList<>(byClass.entrySet());
                classEntries.sort((a, b) -> Long.compare(
                        b.getValue().stream().mapToLong(TestSpec::estimatedUs).sum(),
                        a.getValue().stream().mapToLong(TestSpec::estimatedUs).sum()));

                for (int i = 0; i < classEntries.size(); i += FORK_CHUNK_MAX_CLASSES) {
                    int end = Math.min(i + FORK_CHUNK_MAX_CLASSES, classEntries.size());
                    List<TestSpec> chunkSpecs = new ArrayList<>();
                    long sumUs = 0L;
                    for (int j = i; j < end; j++) {
                        for (TestSpec s : classEntries.get(j).getValue()) {
                            chunkSpecs.add(s);
                            sumUs += s.estimatedUs();
                        }
                    }
                    chunks.add(new ModuleChunk(e.getKey(), chunkSpecs, sumUs));
                }
            }
            chunks.sort(Comparator.comparingLong(ModuleChunk::totalUs).reversed());

            ConcurrentLinkedQueue<ModuleChunk> queue = new ConcurrentLinkedQueue<>(chunks);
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
                    int processedSinceRecycle = 0;
                    try {
                        ModuleChunk chunk;
                        while ((chunk = queue.poll()) != null) {
                            ModuleClasspath mcp = classpaths.get(chunk.moduleId());
                            if (mcp == null) continue;

                            if (proc == null || !proc.isAlive() || processedSinceRecycle >= WORKER_RECYCLE_AFTER_CHUNKS) {
                                stopWorker(proc, toWorker);
                                proc = startWorkerProcess(javaBin, agentCp);
                                toWorker = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                                fromWorker = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
                                processedSinceRecycle = 0;
                            }

                            String modDirB64 = AxiomWorkerMain.b64(mcp.moduleDir() != null ? mcp.moduleDir().toString() : "");
                            String propsB64 = encodeSystemProperties(mcp.systemProperties());
                            String cpB64 = AxiomWorkerMain.b64(String.join(File.pathSeparator, mcp.rawEntries()));
                            StringBuilder testsPayload = new StringBuilder();
                            for (TestSpec s : chunk.specs()) {
                                if (testsPayload.length() > 0) testsPayload.append('\n');
                                testsPayload.append(s.id());
                            }
                            String testsB64 = AxiomWorkerMain.b64(testsPayload.toString());

                            toWorker.write("RUN_CHUNK\t" + chunk.moduleId() + "\t" + modDirB64 + "\t"
                                    + propsB64 + "\t" + cpB64 + "\t" + testsB64 + "\n");
                            toWorker.flush();

                            String reply = null;
                            String line;
                            while ((line = fromWorker.readLine()) != null) {
                                if (line.startsWith(AxiomWorkerMain.PROTO_PREFIX)) {
                                    reply = line;
                                    break;
                                }
                            }
                            if (reply == null) {
                                // Worker crashed mid-chunk -> record failure & force fresh worker next iteration
                                failedCount.addAndGet(chunk.specs().size());
                                failures.add(chunk.moduleId() + " -> forked worker terminated unexpectedly");
                                stopWorker(proc, toWorker);
                                proc = null;
                                continue;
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
                                    String failedId = sep > 0 ? f.substring(0, sep).trim() : null;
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
                            processedSinceRecycle++;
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
            String workerHeap = System.getProperty("axiom.worker.xmx", "2g");
            ProcessBuilder pb = new ProcessBuilder(
                    javaBin,
                    "-Xmx" + workerHeap,
                    "-XX:ReservedCodeCacheSize=512m",
                    "-XX:+UseCodeCacheFlushing",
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
                Class<?> junitCoreCls = cl.loadClass("org.junit.runner.JUnitCore");
                Class<?> requestCls = cl.loadClass("org.junit.runner.Request");
                Object core = junitCoreCls.getDeclaredConstructor().newInstance();
                Method methodReq = requestCls.getMethod("method", Class.class, String.class);
                Method runReq = junitCoreCls.getMethod("run", requestCls);

                for (TestSpec spec : specs) {
                    try {
                        Object req = methodReq.invoke(null, testClass, spec.methodName());
                        Object result = runReq.invoke(core, req);
                        boolean ok = (boolean) result.getClass().getMethod("wasSuccessful").invoke(result);
                        if (ok) {
                            passedCount.incrementAndGet();
                        } else {
                            List<?> failList = (List<?>) result.getClass().getMethod("getFailures").invoke(result);
                            String msg = failList.isEmpty() ? "failed" : String.valueOf(failList.get(0));
                            failedCount.incrementAndGet();
                            failures.add(spec.id() + " -> " + msg);
                        }
                    } catch (Throwable t) {
                        failedCount.incrementAndGet();
                        Throwable cause = t.getCause() != null ? t.getCause() : t;
                        failures.add(spec.id() + " -> " + cause);
                    }
                }
            } else {
                executeJUnit5Direct(testClass, specs, passedCount, failedCount, failures);
            }
        } catch (Throwable t) {
            failedCount.addAndGet(specs.size());
            failures.add(className + " -> " + t);
        }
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
        Class<?> launcherFactoryCls = cl.loadClass("org.junit.platform.launcher.core.LauncherFactory");
        Class<?> reqBuilderCls = cl.loadClass("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder");
        Class<?> selectorsCls = cl.loadClass("org.junit.platform.engine.discovery.DiscoverySelectors");
        Class<?> selectorIface = cl.loadClass("org.junit.platform.engine.DiscoverySelector");
        Class<?> summaryListenerCls = cl.loadClass("org.junit.platform.launcher.listeners.SummaryGeneratingListener");
        Class<?> execListenerIface = cl.loadClass("org.junit.platform.launcher.TestExecutionListener");
        Class<?> discoveryReqIface = cl.loadClass("org.junit.platform.launcher.LauncherDiscoveryRequest");

        List<Object> selectors = new ArrayList<>();
        if (isArchUnit) {
            // ArchUnit @ArchTest fields are discovered at the class level by ArchUnitTestEngine
            Method selectClass = selectorsCls.getMethod("selectClass", Class.class);
            selectors.add(selectClass.invoke(null, testClass));
        } else {
            Method selectUniqueId = selectorsCls.getMethod("selectUniqueId", String.class);
            Method selectMethod = selectorsCls.getMethod("selectMethod", Class.class, String.class);
            for (TestSpec spec : specs) {
                if (spec.uniqueId() != null) {
                    selectors.add(selectUniqueId.invoke(null, spec.uniqueId()));
                } else {
                    String mtd = spec.methodName();
                    int bracket = mtd.indexOf('[');
                    if (bracket > 0) mtd = mtd.substring(0, bracket);
                    selectors.add(selectMethod.invoke(null, testClass, mtd));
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
        launcher.getClass().getMethod("execute", discoveryReqIface, listenerArray.getClass())
                .invoke(launcher, request, listenerArray);

        Object summary = summaryListenerCls.getMethod("getSummary").invoke(listener);
        long succeeded = (long) summary.getClass().getMethod("getTestsSucceededCount").invoke(summary);
        long failed = (long) summary.getClass().getMethod("getTestsFailedCount").invoke(summary);
        passedCount.addAndGet((int) succeeded);
        failedCount.addAndGet((int) failed);
        List<?> failList = (List<?>) summary.getClass().getMethod("getFailures").invoke(summary);
        for (Object f : failList) {
            Object tid = f.getClass().getMethod("getTestIdentifier").invoke(f);
            Object ex = f.getClass().getMethod("getException").invoke(f);
            String display = String.valueOf(tid.getClass().getMethod("getDisplayName").invoke(tid));
            failures.add(testClass.getName() + "#" + display + " -> " + ex);
        }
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
