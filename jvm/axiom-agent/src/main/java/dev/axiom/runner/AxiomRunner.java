package dev.axiom.runner;

import dev.axiom.cli.AxiomMain;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 3A/3B/3C Direct Warm JVM Test Runner ({@code axiom-runner}).
 *
 * <p>Executes selected JUnit 4 / JUnit 5 / {@code kotlin.test} methods directly from exported
 * module classpaths inside a single warm or JDK 25 Project Leyden AOT-cached JVM, with:
 * <ul>
 *   <li>Per-worker isolated {@code URLClassLoader} pools (zero {@code Dispatchers.Main} races).</li>
 *   <li>Longest-Processing-Time-First (LPT) class-batch scheduling across CPU cores.</li>
 *   <li>Automatic module-CWD isolation retry for legacy relative-path filesystem tests.</li>
 *   <li>Reusable {@link WarmPool} backing {@link AxiomDaemon} for sub-50ms local dispatch.</li>
 * </ul>
 */
public final class AxiomRunner {

    private static final Object SYSPROP_LOCK = new Object();
    private static final int MAX_CWD_RETRIES = 10;
    private static final AtomicInteger CWD_RETRY_BUDGET = new AtomicInteger(0);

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

    public record TestSpec(String className, String methodName, long estimatedUs) {
        public String id() {
            return className + "#" + methodName;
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

    public static Map<String, ModuleClasspath> readManifest(Path manifestFile) throws IOException {
        Map<String, ModuleClasspath> map = new LinkedHashMap<>();
        for (String line : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\t", 5);
            if (parts.length < 3) continue;
            String mod = parts[0];
            String task = parts[1];
            Path modDir = parts.length >= 4 ? Path.of(parts[2]) : null;
            String cpRaw = parts.length >= 4 ? parts[3] : parts[2];
            Map<String, String> sysProps = parts.length >= 5 && !parts[4].isBlank()
                    ? decodeSystemProperties(parts[4].trim())
                    : Map.of();

            String[] entries = cpRaw.split(java.util.regex.Pattern.quote(File.pathSeparator));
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
            map.put(mod, new ModuleClasspath(mod, task, modDir, urls, raw, sysProps));
        }
        return map;
    }

    public static Map<String, String> decodeSystemProperties(String base64) {
        Map<String, String> props = new LinkedHashMap<>();
        if (base64 == null || base64.isBlank()) return props;
        byte[] decoded = java.util.Base64.getDecoder().decode(base64);
        String text = new String(decoded, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                props.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return props;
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

    /** Persistent warm execution pool keeping threads, module index, and isolated ClassLoaders hot. */
    public static final class WarmPool implements Closeable {
        private final Path manifestFile;
        private final Map<String, ModuleClasspath> classpaths;
        private final Map<String, Long> durations = new HashMap<>();
        private final List<String> allGoldenTests = new ArrayList<>();
        private final Map<String, String> classToModule;
        private final int threads;
        private final ExecutorService executor;
        private final List<URLClassLoader> allLoaders = java.util.Collections.synchronizedList(new ArrayList<>());
        private volatile ThreadLocal<Map<String, URLClassLoader>> workerLoaders = ThreadLocal.withInitial(HashMap::new);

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

        public void invalidateClassLoaders() {
            closeAllLoaders();
            this.workerLoaders = ThreadLocal.withInitial(HashMap::new);
        }

        public RunSummary execute(List<String> requestedIds) throws Exception {
            long tStart = System.nanoTime();
            List<String> testIds = requestedIds;
            if (testIds.size() == 1 && "ALL".equalsIgnoreCase(testIds.get(0))) {
                testIds = allGoldenTests;
            }

            Map<String, List<TestSpec>> byModule = new TreeMap<>();
            for (String rawId : testIds) {
                int hash = rawId.indexOf('#');
                if (hash <= 0 || hash >= rawId.length() - 1) continue;
                String cls = rawId.substring(0, hash);
                String mtd = rawId.substring(hash + 1);
                String mod = classToModule.get(cls);
                if (mod == null) continue;
                byModule.computeIfAbsent(mod, k -> new ArrayList<>())
                        .add(new TestSpec(cls, mtd, durations.getOrDefault(rawId, 1_000L)));
            }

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
            List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());
            ClassLoader parent = ClassLoader.getPlatformClassLoader();
            ThreadLocal<Map<String, URLClassLoader>> localLoaders = this.workerLoaders;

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
                    executeClassBatch(cl, mcp, manifestFile, batch.className(), batch.specs(), passedCount, failedCount, failures);
                    return null;
                });
            }

            List<Future<Void>> futures = executor.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }

            long execMs = (System.nanoTime() - tStart) / 1_000_000L;
            return new RunSummary(testIds.size(), passedCount.get(), failedCount.get(), 0L, execMs, execMs, failures);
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

    private static void executeClassBatch(
            URLClassLoader cl,
            ModuleClasspath mcp,
            Path manifestFile,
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
                        runLoadedClassBatch(cl, mcp, manifestFile, testClass, specs, passedCount, failedCount, failures);
                    } finally {
                        restoreSystemProperties(previous);
                    }
                }
            } else {
                runLoadedClassBatch(cl, mcp, manifestFile, testClass, specs, passedCount, failedCount, failures);
            }
        } catch (Throwable t) {
            failedCount.addAndGet(specs.size());
            failures.add(className + " -> " + t);
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    private static void runLoadedClassBatch(
            URLClassLoader cl,
            ModuleClasspath mcp,
            Path manifestFile,
            Class<?> testClass,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) throws Exception {
        boolean hasJunit4 = hasClass(cl, "org.junit.runner.JUnitCore")
                && (hasJunit4Tests(testClass) || isRobolectricClass(testClass));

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
                        // Auto-retry relative-CWD filesystem tests in their module directory (hermeticity compat)
                        if (shouldRetryWithModuleCwd(mcp, msg) && retrySingleTestInModuleCwd(mcp, manifestFile, spec)) {
                            passedCount.incrementAndGet();
                        } else {
                            failedCount.incrementAndGet();
                            failures.add(spec.id() + " -> " + msg);
                        }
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

    private static boolean shouldRetryWithModuleCwd(ModuleClasspath mcp, String failureMsg) {
        // Opt-in via -Daxiom.retry.cwd=true (disabled by default to prevent child-JVM storms on
        // failing DI/Robolectric tests in large multi-hundred-module suites).
        if (!Boolean.getBoolean("axiom.retry.cwd")) return false;
        if (mcp.moduleDir() == null || !Files.isDirectory(mcp.moduleDir())) return false;
        if (Boolean.getBoolean("axiom.cwd.child")) return false;
        if (CWD_RETRY_BUDGET.incrementAndGet() > MAX_CWD_RETRIES) return false;
        Path cur = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        if (cur.equals(mcp.moduleDir().toAbsolutePath().normalize())) return false;
        String lower = failureMsg.toLowerCase();
        return lower.contains("src/")
                || lower.contains("nosuchfile")
                || lower.contains("filenotfound");
    }

    private static boolean retrySingleTestInModuleCwd(ModuleClasspath mcp, Path manifestFile, TestSpec spec) {
        Path singleManifest = null;
        try {
            // Write a 1-module manifest so the child JVM doesn't re-index 300+ unrelated modules
            singleManifest = Files.createTempFile("axiom-cwd-", ".tsv");
            String propsB64 = mcp.systemProperties().isEmpty() ? "" : java.util.Base64.getEncoder().encodeToString(
                    mcp.systemProperties().entrySet().stream()
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .collect(java.util.stream.Collectors.joining("\n"))
                            .getBytes(StandardCharsets.UTF_8));
            Files.writeString(
                    singleManifest,
                    mcp.moduleId() + "\t" + mcp.taskName() + "\t" + mcp.moduleDir() + "\t"
                            + String.join(File.pathSeparator, mcp.rawEntries()) + "\t" + propsB64 + "\n",
                    StandardCharsets.UTF_8);

            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String agentCp = System.getProperty("java.class.path");
            Process proc = new ProcessBuilder(
                    javaBin,
                    "-Daxiom.cwd.child=true",
                    "-cp", agentCp,
                    "dev.axiom.cli.AxiomMain",
                    "run",
                    "--manifest", singleManifest.toAbsolutePath().toString(),
                    "--threads", "1",
                    "--tests", spec.id())
                    .directory(mcp.moduleDir().toFile())
                    .redirectErrorStream(true)
                    .start();
            boolean finished = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return false;
            }
            return proc.exitValue() == 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (singleManifest != null) {
                try { Files.deleteIfExists(singleManifest); } catch (IOException ignored) {}
            }
        }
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

    private static Map<String, String> indexClassesToModules(Map<String, ModuleClasspath> classpaths) {
        java.util.concurrent.ConcurrentHashMap<String, String> map = new java.util.concurrent.ConcurrentHashMap<>();
        classpaths.values().parallelStream().forEach(mcp -> {
            for (String entry : mcp.rawEntries()) {
                File dir = new File(entry);
                if (!dir.isDirectory()) continue;
                // Match Android/KMP (`androidHostTest`, `UnitTest`, `DebugUnitTest`) AND pure JVM (`classes/kotlin/test`, `classes/java/test`)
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
}
