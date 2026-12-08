package dev.axiom.runner;

import dev.axiom.cli.AxiomMain;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 3A/3B Direct Warm JVM Test Runner ({@code axiom-runner}).
 *
 * <p>Executes selected JUnit 4 / {@code kotlin.test} test methods directly from Gradle's exported
 * module classpaths inside a single warm JVM (or JDK 25+ Project Leyden AOT-cached JVM), completely
 * bypassing Gradle's {@code Test} task startup, per-module JVM forks, and classpath discovery scans.
 * Uses Longest-Processing-Time-First (LPT) scheduling across module workers.
 */
public final class AxiomRunner {

    private AxiomRunner() {}

    public record ModuleClasspath(String moduleId, String taskName, List<URL> urls, List<String> rawEntries) {}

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
            String[] parts = line.split("\t", 3);
            if (parts.length < 3) continue;
            String mod = parts[0];
            String task = parts[1];
            String[] entries = parts[2].split(java.util.regex.Pattern.quote(File.pathSeparator));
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
            map.put(mod, new ModuleClasspath(mod, task, urls, raw));
        }
        return map;
    }

    public static RunSummary run(
            Path manifestFile,
            List<String> testIds,
            Path goldenFile,
            int threads) throws Exception {
        long t0 = System.nanoTime();
        Map<String, ModuleClasspath> classpaths = readManifest(manifestFile);

        // Load historical durations for LPT scheduling (longest tests scheduled first)
        Map<String, Long> durations = new HashMap<>();
        if (goldenFile != null && Files.isRegularFile(goldenFile)) {
            AxiomMain.GoldenStore golden = AxiomMain.readGolden(goldenFile);
            for (AxiomMain.WitnessRecord r : golden.tests().values()) {
                durations.put(r.testId(), r.durationUs());
            }
            if (testIds.size() == 1 && "ALL".equalsIgnoreCase(testIds.get(0))) {
                testIds = new ArrayList<>(golden.tests().keySet());
            }
        }

        // Map each class -> owning module by checking compiled class directories in manifest
        Map<String, String> classToModule = indexClassesToModules(classpaths);
        Map<String, List<TestSpec>> byModule = new TreeMap<>();
        for (String rawId : testIds) {
            int hash = rawId.indexOf('#');
            if (hash <= 0 || hash >= rawId.length() - 1) continue;
            String cls = rawId.substring(0, hash);
            String mtd = rawId.substring(hash + 1);
            String mod = classToModule.get(cls);
            if (mod == null) {
                // Fallback: try first module that can load the class later
                mod = "__auto__";
            }
            byModule.computeIfAbsent(mod, k -> new ArrayList<>())
                    .add(new TestSpec(cls, mtd, durations.getOrDefault(rawId, 1_000L)));
        }

        // Group by (module, className) so we shard across ALL CPU cores via LPT bin-packing
        // while keeping methods of the same test class sequential on one isolated worker ClassLoader.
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

        // Per-worker isolated ClassLoader pool: each worker thread gets its own URLClassLoader per
        // module so static singletons like `Dispatchers.Main` NEVER race across concurrent test classes!
        List<URLClassLoader> allLoaders = java.util.Collections.synchronizedList(new ArrayList<>());
        ClassLoader parent = ClassLoader.getPlatformClassLoader();
        ThreadLocal<Map<String, URLClassLoader>> workerLoaders = ThreadLocal.withInitial(HashMap::new);
        long tSetup = System.nanoTime();

        int workerCount = Math.max(1, Math.min(threads, Math.max(1, batches.size())));
        AtomicInteger passedCount = new AtomicInteger();
        AtomicInteger failedCount = new AtomicInteger();
        List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());

        // LPT: schedule heaviest test classes first across all worker threads!
        batches.sort(Comparator.comparingLong(ClassBatch::totalUs).reversed());

        ExecutorService pool = Executors.newFixedThreadPool(workerCount);
        try {
            List<Callable<Void>> tasks = new ArrayList<>(batches.size());
            for (ClassBatch batch : batches) {
                ModuleClasspath mcp = classpaths.get(batch.moduleId());
                if (mcp == null) {
                    continue;
                }
                tasks.add(() -> {
                    URLClassLoader cl = workerLoaders.get().computeIfAbsent(batch.moduleId(), k -> {
                        URLClassLoader created = new URLClassLoader(mcp.urls.toArray(new URL[0]), parent);
                        allLoaders.add(created);
                        return created;
                    });
                    executeClassBatch(cl, batch.className(), batch.specs(), passedCount, failedCount, failures);
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
            for (URLClassLoader cl : allLoaders) {
                try {
                    cl.close();
                } catch (IOException ignored) {
                }
            }
        }

        long tEnd = System.nanoTime();
        return new RunSummary(
                testIds.size(),
                passedCount.get(),
                failedCount.get(),
                (tSetup - t0) / 1_000_000L,
                (tEnd - tSetup) / 1_000_000L,
                (tEnd - t0) / 1_000_000L,
                failures);
    }

    private static void executeClassBatch(
            URLClassLoader cl,
            String className,
            List<TestSpec> specs,
            AtomicInteger passedCount,
            AtomicInteger failedCount,
            List<String> failures) {
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            Class<?> testClass = cl.loadClass(className);
            boolean hasJunit4 = hasClass(cl, "org.junit.runner.JUnitCore") && hasJunit4Tests(testClass);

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
                            failedCount.incrementAndGet();
                            List<?> failList = (List<?>) result.getClass().getMethod("getFailures").invoke(result);
                            String msg = failList.isEmpty() ? "failed" : String.valueOf(failList.get(0));
                            failures.add(spec.id() + " -> " + msg);
                        }
                    } catch (Throwable t) {
                        failedCount.incrementAndGet();
                        Throwable cause = t.getCause() != null ? t.getCause() : t;
                        failures.add(spec.id() + " -> " + cause);
                    }
                }
            } else {
                // Direct lightweight reflection fallback for JUnit 5 / kotlin.test methods without JUnit 4
                executeJUnit5Direct(testClass, specs, passedCount, failedCount, failures);
            }
        } catch (Throwable t) {
            failedCount.addAndGet(specs.size());
            failures.add(className + " -> " + t);
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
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

    /** Maps compiled test class names -> module IDs by checking non-jar class directories in each module's classpath. */
    private static Map<String, String> indexClassesToModules(Map<String, ModuleClasspath> classpaths) {
        Map<String, String> map = new HashMap<>();
        for (ModuleClasspath mcp : classpaths.values()) {
            for (String entry : mcp.rawEntries()) {
                File dir = new File(entry);
                if (!dir.isDirectory()) continue;
                // Only scan test class output dirs (fast: skips huge dependency JARs!)
                if (!entry.contains("Test") && !entry.contains("/test/")) continue;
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
        }
        return map;
    }
}
