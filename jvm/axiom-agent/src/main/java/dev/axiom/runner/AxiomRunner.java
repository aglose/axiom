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

    private static final ThreadLocal<WorkerOptions> NEXT_OPTIONS = ThreadLocal.withInitial(() -> WorkerOptions.DEFAULT);

    /** Options for the next run or daemon created by the CLI on this thread. */
    public static void configureWorkerOptions(Map<String, String> flags, boolean daemon) {
        NEXT_OPTIONS.remove();
        NEXT_OPTIONS.set(WorkerOptions.parse(flags, daemon));
    }

    private static final Object SYSPROP_LOCK = new Object();
    private static final int MAX_LIVE_LOADERS_PER_THREAD = 2;
    private static final int FORK_CHUNK_MAX_CLASSES = 20;
    private static final int CHUNKS_PER_WORKER = 8;
    private static final long MIN_CHUNK_US = 250_000L;
    /** A comma, when it is followed by the start of another test id. */
    private static final Pattern TEST_ID_SEPARATOR = Pattern.compile(",(?=\\s*(?:[\\w$.]+#|\\[engine:|(?:[\\w$]+\\.)+\\p{Lu}[\\w$]*(?:,|$)))");
    private static final String DEFAULT_WORKER_HEAP = "2g";
    /** Smallest heap the automatic sizing will give a worker before it starts fewer workers instead. */
    private static final String MIN_AUTO_WORKER_HEAP = "1g";
    /** Start of the run-summary note that reports what one heavy class cost (wall, GC, peak heap). */
    public static final String HEAVY_CLASS_NOTE = "heavy class ";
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

    /**
     * Memory a heavy worker uses outside its heap. Heavy workers run the JVM's default collector
     * (G1 on a CI machine) rather than SerialGC, and G1's marking bitmaps, card table and
     * remembered sets grow with the heap, as do the GC threads' stacks: an eighth of the heap,
     * at least what a normal worker is given.
     */
    static long heavyNonHeapBytes(long heapBytes) {
        return Math.max(WORKER_NON_HEAP_BYTES, heapBytes / 8L);
    }

    /** The largest heavy heap whose worker fits in {@code totalBytes}, outside memory included. */
    static long largestHeavyHeapIn(long totalBytes) {
        return Math.min(totalBytes - WORKER_NON_HEAP_BYTES, totalBytes / 9L * 8L);
    }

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
     * @param excludes the task's exclude patterns ({@code Test.exclude}), Ant-style, against the
     *     path of a class file in a test classes directory: Gradle runs no class file they match.
     *     Include patterns and include/exclude specs (closures) are not exported: ignoring them
     *     only runs more than Gradle does, never less
     * @param otherTaskExcludes every other {@code Test} task of the project, by name, with its
     *     exclude patterns. A class this task leaves out may still run in one of them
     * @param declaredInputs digest of extra Gradle Test inputs, or null for a task without them
     * @param byClass the {@code classEngine} and {@code testngOption} lines, see {@link #enginesByClass}
     */
    public record Launch(
            Path workingDir,
            String javaExecutable,
            List<String> jvmArgs,
            List<Path> testClassesDirs,
            long forkEvery,
            Path tmpDir,
            List<String> excludes,
            Map<String, List<String>> otherTaskExcludes,
            String testFramework,
            List<String> includes,
            List<String> includeTags,
            List<String> excludeTags,
            List<String> includeEngines,
            List<String> excludeEngines,
            List<String> incompleteFields,
            List<String> filterIncludes,
            List<String> filterExcludes,
            String filterFailOnNoMatching,
            List<String> includeCategories,
            List<String> excludeCategories,
            List<String> includeGroups,
            List<String> excludeGroups,
            String envOverridesHash,
            String javaRelease,
            List<String> byClass,
            String declaredInputs) {
        public static final Launch NONE = new Launch(null, null, List.of(), List.of(), 0L, null);

        /** A launch without include or exclude patterns. */
        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, List.of(), Map.of(), null);
        }

        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir, List<String> excludes, Map<String, List<String>> otherTaskExcludes) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, excludes, otherTaskExcludes, null);
        }

        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir, List<String> excludes, Map<String, List<String>> otherTaskExcludes, String testFramework) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, excludes, otherTaskExcludes,
                    testFramework, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        }

        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir, List<String> excludes, Map<String, List<String>> otherTaskExcludes, String testFramework,
                List<String> includes, List<String> includeTags, List<String> excludeTags,
                List<String> includeEngines, List<String> excludeEngines, List<String> incompleteFields) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, excludes, otherTaskExcludes,
                    testFramework, includes, includeTags, excludeTags, includeEngines, excludeEngines, incompleteFields,
                    List.of(), List.of(), null, List.of(), List.of(), List.of(), List.of(), null);
        }

        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir, List<String> excludes, Map<String, List<String>> otherTaskExcludes, String testFramework,
                List<String> includes, List<String> includeTags, List<String> excludeTags,
                List<String> includeEngines, List<String> excludeEngines, List<String> incompleteFields,
                List<String> filterIncludes, List<String> filterExcludes, String filterFailOnNoMatching,
                List<String> includeCategories, List<String> excludeCategories,
                List<String> includeGroups, List<String> excludeGroups) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, excludes, otherTaskExcludes,
                    testFramework, includes, includeTags, excludeTags, includeEngines, excludeEngines, incompleteFields,
                    filterIncludes, filterExcludes, filterFailOnNoMatching, includeCategories, excludeCategories,
                    includeGroups, excludeGroups, null, null, List.of(), null);
        }

        public Launch(
                Path workingDir, String javaExecutable, List<String> jvmArgs, List<Path> testClassesDirs, long forkEvery,
                Path tmpDir, List<String> excludes, Map<String, List<String>> otherTaskExcludes, String testFramework,
                List<String> includes, List<String> includeTags, List<String> excludeTags,
                List<String> includeEngines, List<String> excludeEngines, List<String> incompleteFields,
                List<String> filterIncludes, List<String> filterExcludes, String filterFailOnNoMatching,
                List<String> includeCategories, List<String> excludeCategories,
                List<String> includeGroups, List<String> excludeGroups, String envOverridesHash) {
            this(workingDir, javaExecutable, jvmArgs, testClassesDirs, forkEvery, tmpDir, excludes, otherTaskExcludes,
                    testFramework, includes, includeTags, excludeTags, includeEngines, excludeEngines, incompleteFields,
                    filterIncludes, filterExcludes, filterFailOnNoMatching, includeCategories, excludeCategories,
                    includeGroups, excludeGroups, envOverridesHash, null, List.of(), null);
        }

        /**
         * The engines of this task that Axiom selects by class and not by test: {@code spock}, {@code kotest}
         * and {@code testng}. The id of such a test is the name of its class, without a {@code #}.
         */
        public Set<String> enginesByClass() {
            if (byClass.isEmpty()) return Set.of();
            Set<String> out = new java.util.TreeSet<>();
            for (String line : byClass) {
                String engine = line.startsWith("classEngine=") ? line.substring("classEngine=".length()) : null;
                if (engine != null && (includeEngines.isEmpty() || includeEngines.contains(engine) || "testng".equals(engine))
                        && !excludeEngines.contains(engine)) {
                    out.add(engine);
                }
            }
            return out;
        }

        /** Whether the row is a Surefire or Failsafe execution, which only Maven can run. */
        public boolean isMaven() {
            return testFramework != null && testFramework.startsWith("maven-");
        }

        /** This launch with other JVM arguments. */
        Launch withJvmArgs(List<String> args) {
            return new Launch(workingDir, javaExecutable, args, testClassesDirs, forkEvery, tmpDir, excludes,
                    otherTaskExcludes, testFramework, includes, includeTags, excludeTags, includeEngines, excludeEngines,
                    incompleteFields, filterIncludes, filterExcludes, filterFailOnNoMatching, includeCategories,
                    excludeCategories, includeGroups, excludeGroups, envOverridesHash, javaRelease, byClass, declaredInputs);
        }

        /**
         * Whether the task's exclude patterns let the class file at {@code relativePath} (with '/'
         * separators, relative to its test classes directory) through, as
         * {@code testClassesDirs.asFileTree.matching(patterns)} does: no pattern matches the file
         * or a directory it is in.
         */
        public boolean patternsAllow(String relativePath) {
            // In Maven the include patterns alone tell the unit tests of a module from its integration tests
            if (isMaven()) return patternsAllowIncludeAndExclude(relativePath);
            return !excludedBy(excludes, relativePath);
        }

        /**
         * Whether both the task's {@code include} and {@code exclude} patterns allow the class file
         * at {@code relativePath}. Used for task-membership discovery ({@code TMEM:}) so a class
         * suppressed by {@code includes} at baseline is not recorded as runnable until included.
         */
        public boolean patternsAllowIncludeAndExclude(String relativePath) {
            if (excludedBy(excludes, relativePath)) return false;
            if (includes == null || includes.isEmpty()) return true;
            for (String p : includes) {
                if (antMatches(p, relativePath)) return true;
            }
            return false;
        }

        /**
         * Whether no {@code Test} task of the project runs the class file at {@code relativePath}:
         * this task's exclude patterns leave it out, and so do those of every other test task of
         * the project. Only then is a test of it one that Gradle does not run either.
         */
        public boolean noTaskOfTheProjectRuns(String relativePath) {
            if (patternsAllow(relativePath)) return false;
            for (List<String> other : otherTaskExcludes.values()) {
                if (!excludedBy(other, relativePath)) return false;
            }
            return true;
        }

        private static boolean excludedBy(List<String> patterns, String relativePath) {
            if (patterns.isEmpty()) return false;
            String path = relativePath;
            while (true) {
                for (String p : patterns) {
                    if (antMatches(p, path)) return true;
                }
                int slash = path.lastIndexOf('/');
                if (slash <= 0) return false;
                path = path.substring(0, slash);
            }
        }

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
            List<String> excludes = new ArrayList<>();
            Map<String, List<String>> otherTaskExcludes = new TreeMap<>();
            String testFramework = null;
            List<String> includes = new ArrayList<>();
            List<String> includeTags = new ArrayList<>();
            List<String> excludeTags = new ArrayList<>();
            List<String> includeEngines = new ArrayList<>();
            List<String> excludeEngines = new ArrayList<>();
            List<String> incompleteFields = new ArrayList<>();
            List<String> filterIncludes = new ArrayList<>();
            List<String> filterExcludes = new ArrayList<>();
            String filterFailOnNoMatching = null;
            List<String> includeCategories = new ArrayList<>();
            List<String> excludeCategories = new ArrayList<>();
            List<String> includeGroups = new ArrayList<>();
            List<String> excludeGroups = new ArrayList<>();
            String declaredInputs = null;
            String envOverridesHash = null;
            String javaRelease = null;
            List<String> byClass = new ArrayList<>();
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
                        case "testFramework" -> testFramework = value.isBlank() ? null : value;
                        case "include" -> {
                            if (!value.isBlank()) includes.add(value);
                        }
                        case "exclude" -> {
                            if (!value.isBlank()) excludes.add(value);
                        }
                        case "includeTag" -> {
                            if (!value.isBlank()) includeTags.add(value);
                        }
                        case "excludeTag" -> {
                            if (!value.isBlank()) excludeTags.add(value);
                        }
                        case "includeEngine" -> {
                            if (!value.isBlank()) includeEngines.add(value);
                        }
                        case "excludeEngine" -> {
                            if (!value.isBlank()) excludeEngines.add(value);
                        }
                        case "filterInclude" -> {
                            if (!value.isBlank()) filterIncludes.add(value);
                        }
                        case "filterExclude" -> {
                            if (!value.isBlank()) filterExcludes.add(value);
                        }
                        case "filterFailOnNoMatching" -> filterFailOnNoMatching = value.isBlank() ? null : value;
                        case "includeCategory" -> {
                            if (!value.isBlank()) includeCategories.add(value);
                        }
                        case "excludeCategory" -> {
                            if (!value.isBlank()) excludeCategories.add(value);
                        }
                        case "includeGroup" -> {
                            if (!value.isBlank()) includeGroups.add(value);
                        }
                        case "excludeGroup" -> {
                            if (!value.isBlank()) excludeGroups.add(value);
                        }
                        case "declaredInputs" -> declaredInputs = value;
                        case "envOverridesHash" -> envOverridesHash = value.isBlank() ? null : value;
                        case "classEngine", "testngOption" -> byClass.add(line);
                        case "javaRelease" -> javaRelease = value.isBlank() ? null : value;
                        case "incomplete" -> {
                            if (!value.isBlank()) incompleteFields.add(value);
                        }
                        case "otherTask" -> {
                            if (!value.isBlank()) otherTaskExcludes.computeIfAbsent(value, k -> new ArrayList<>());
                        }
                        case "otherExclude" -> {
                            // <task name>:<pattern>; a task name has no ':'
                            int colon = value.indexOf(':');
                            if (colon > 0 && colon < value.length() - 1) {
                                otherTaskExcludes.computeIfAbsent(value.substring(0, colon), k -> new ArrayList<>())
                                        .add(value.substring(colon + 1));
                            }
                        }
                        default -> {
                            // written by a newer export script
                        }
                    }
                } catch (RuntimeException badValue) {
                    // one unusable value must not cost the row
                }
            }
            Map<String, List<String>> others = new TreeMap<>();
            otherTaskExcludes.forEach((k, v) -> others.put(k, List.copyOf(v)));
            return new Launch(workingDir, java, List.copyOf(jvmArgs), List.copyOf(classesDirs), forkEvery, tmpDir,
                    List.copyOf(excludes), Collections.unmodifiableMap(others), testFramework,
                    List.copyOf(includes), List.copyOf(includeTags), List.copyOf(excludeTags),
                    List.copyOf(includeEngines), List.copyOf(excludeEngines), List.copyOf(incompleteFields),
                    List.copyOf(filterIncludes), List.copyOf(filterExcludes), filterFailOnNoMatching,
                    List.copyOf(includeCategories), List.copyOf(excludeCategories),
                    List.copyOf(includeGroups), List.copyOf(excludeGroups), envOverridesHash, javaRelease,
                    List.copyOf(byClass), declaredInputs);
        }

        /** The manifest column for this launch (what the export script writes). */
        public String encode() {
            StringBuilder sb = new StringBuilder();
            if (workingDir != null) sb.append("workingDir=").append(workingDir).append('\n');
            if (javaExecutable != null) sb.append("javaExecutable=").append(javaExecutable).append('\n');
            if (javaRelease != null) sb.append("javaRelease=").append(javaRelease).append('\n');
            for (Path d : testClassesDirs) sb.append("testClassesDir=").append(d).append('\n');
            sb.append("forkEvery=").append(forkEvery).append('\n');
            if (tmpDir != null) sb.append("tmpDir=").append(tmpDir).append('\n');
            if (testFramework != null && !testFramework.isBlank()) sb.append("testFramework=").append(testFramework).append('\n');
            for (String p : includes) sb.append("include=").append(p).append('\n');
            for (String t : includeTags) sb.append("includeTag=").append(t).append('\n');
            for (String t : excludeTags) sb.append("excludeTag=").append(t).append('\n');
            for (String e : includeEngines) sb.append("includeEngine=").append(e).append('\n');
            for (String e : excludeEngines) sb.append("excludeEngine=").append(e).append('\n');
            for (String p : filterIncludes) sb.append("filterInclude=").append(p).append('\n');
            for (String p : filterExcludes) sb.append("filterExclude=").append(p).append('\n');
            if (filterFailOnNoMatching != null && !filterFailOnNoMatching.isBlank()) {
                sb.append("filterFailOnNoMatching=").append(filterFailOnNoMatching).append('\n');
            }
            for (String c : includeCategories) sb.append("includeCategory=").append(c).append('\n');
            for (String c : excludeCategories) sb.append("excludeCategory=").append(c).append('\n');
            for (String g : includeGroups) sb.append("includeGroup=").append(g).append('\n');
            for (String g : excludeGroups) sb.append("excludeGroup=").append(g).append('\n');
            if (envOverridesHash != null && !envOverridesHash.isBlank()) {
                sb.append("envOverridesHash=").append(envOverridesHash).append('\n');
            }
            if (declaredInputs != null) sb.append("declaredInputs=").append(declaredInputs).append('\n');
            for (String line : byClass) sb.append(line).append('\n');
            for (String f : incompleteFields) sb.append("incomplete=").append(f).append('\n');
            for (String a : jvmArgs) sb.append("jvmArg=").append(a).append('\n');
            for (String p : excludes) sb.append("exclude=").append(p).append('\n');
            otherTaskExcludes.forEach((task, patterns) -> {
                sb.append("otherTask=").append(task).append('\n');
                for (String p : patterns) sb.append("otherExclude=").append(task).append(':').append(p).append('\n');
            });
            return Base64.getEncoder().encodeToString(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Task-configured environment variable overrides loaded from the owner-only {@code <manifest>.env}
     * sidecar and hash-verified against {@link Launch#envOverridesHash()}.
     */
    public record EnvOverrides(Map<String, String> set, Set<String> unset, boolean missing) {
        public static final EnvOverrides NONE = new EnvOverrides(Map.of(), Set.of(), false);
        public static final EnvOverrides MISSING = new EnvOverrides(Map.of(), Set.of(), true);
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
            String key,
            List<String> missingEntries,
            EnvOverrides envOverrides) {
        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties, String maxHeap, Launch launch, String key,
                List<String> missingEntries) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap, launch, key,
                    missingEntries, EnvOverrides.NONE);
        }

        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties, String maxHeap, Launch launch, String key) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap, launch, key,
                    List.of(), EnvOverrides.NONE);
        }

        public ModuleClasspath(String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, Map.of(), "", Launch.NONE, moduleId,
                    List.of(), EnvOverrides.NONE);
        }

        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, "", Launch.NONE, moduleId,
                    List.of(), EnvOverrides.NONE);
        }

        public ModuleClasspath(
                String moduleId, String taskName, Path moduleDir, List<URL> urls, List<String> rawEntries,
                Map<String, String> systemProperties, String maxHeap) {
            this(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap, Launch.NONE, moduleId,
                    List.of(), EnvOverrides.NONE);
        }

        /** The Gradle path of the test task, for example {@code :feature:foo:testDebugUnitTest}. */
        public String taskPath() {
            return (":".equals(moduleId) ? "" : moduleId) + ":" + taskName;
        }

        /** The directory the task's test JVM runs in: Gradle's default is the project directory. */
        public Path workingDir() {
            return launch.workingDir() != null ? launch.workingDir() : moduleDir;
        }

        /**
         * The task's JVM arguments, with each {@code @file} replaced by the arguments in it, as the java
         * launcher does. One that is missing or not UTF-8 stays as it is.
         */
        public List<String> expandedJvmArgs() {
            return WorkerLauncher.expandArgFiles(launch.jvmArgs(), WorkerLauncher.processDir(this));
        }

        ModuleClasspath withKey(String newKey) {
            return new ModuleClasspath(moduleId, taskName, moduleDir, urls, rawEntries, systemProperties, maxHeap,
                    launch, newKey, missingEntries, envOverrides);
        }
    }

    /** See {@link TestExecution.Requested}. */
    public record TestSpec(String className, String methodName, String uniqueId, long estimatedUs, String nestedClass) {
        public TestSpec(String className, String methodName, String uniqueId, long estimatedUs) {
            this(className, methodName, uniqueId, estimatedUs, null);
        }

        public TestSpec(String className, String methodName, long estimatedUs) {
            this(className, methodName, null, estimatedUs);
        }

        TestExecution.Requested requested() {
            return new TestExecution.Requested(className, methodName, uniqueId, nestedClass);
        }

        public String id() {
            return requested().id();
        }

        /** The class that Gradle reports the test under. */
        String reportedClass() {
            return nestedClass != null ? nestedClass : className;
        }

        /** This test of a nested class, run by a test class that inherits the nested class. */
        TestSpec inheritedBy(String testClass) {
            return new TestSpec(testClass, methodName, null, estimatedUs, className);
        }
    }

    /**
     * @param notes things that are not failures but must not go unseen: a requested name that
     *     no longer exists and was covered by running its class, a class that only passed when
     *     run alone
     * @param timeline when the first failure was known and when each kind of worker was done,
     *     or null for a run that ran nothing
     */
    /** Requested tests of the last run that no module classpath has (they did not run). */
    public static final java.util.concurrent.atomic.AtomicInteger LAST_UNMATCHED = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * {@code passed}, {@code failed} and {@code skipped} count requested tests once per test
     * task they ran in, whatever number of invocations each had; {@code failed} also counts
     * failures that belong to no requested test.
     *
     * @param skipped requested tests that were skipped ({@code @Ignore}, {@code @Disabled}) or
     *     stopped on a failed assumption
     * @param reconciliation what became of every requested id, or null when the summary does
     *     not come from a run of ids
     */
    public record RunSummary(
            int totalRequested,
            int passed,
            int failed,
            long setupMs,
            long execMs,
            long totalMs,
            List<String> failures,
            List<String> notes,
            RunTimeline.Snapshot timeline,
            int skipped,
            Reconciliation.Report reconciliation) {
        public RunSummary(
                int totalRequested, int passed, int failed, long setupMs, long execMs, long totalMs, List<String> failures) {
            this(totalRequested, passed, failed, setupMs, execMs, totalMs, failures, List.of(), null);
        }

        public RunSummary(
                int totalRequested, int passed, int failed, long setupMs, long execMs, long totalMs,
                List<String> failures, List<String> notes) {
            this(totalRequested, passed, failed, setupMs, execMs, totalMs, failures, notes, null);
        }

        public RunSummary(
                int totalRequested, int passed, int failed, long setupMs, long execMs, long totalMs,
                List<String> failures, List<String> notes, RunTimeline.Snapshot timeline) {
            this(totalRequested, passed, failed, setupMs, execMs, totalMs, failures, notes, timeline, 0, null);
        }

        /** The same summary with the account of every requested id. */
        public RunSummary withReconciliation(Reconciliation.Report report) {
            return new RunSummary(totalRequested, passed, failed, setupMs, execMs, totalMs, failures, notes, timeline,
                    skipped, report);
        }
    }

    /** No requested test is on any module classpath; the account of every id is still there. */
    public static final class NothingMatchedException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final transient Reconciliation.Report report;

        NothingMatchedException(Reconciliation.Report report, String message) {
            super(message);
            this.report = report;
        }

        public Reconciliation.Report report() {
            return report;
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
     * starts ({@code fqcn#}, {@code [engine:} or the name of a class on its own), so commas inside a test name are kept. Whitespace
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

    /**
     * Gradle daemons, Kotlin compile daemons and Gradle worker processes that are running now,
     * of any user and any job on the machine: the memory reserve accounts for all of them.
     * {@link #stopBuildDaemons} stops only those of this job ({@link #sameJob}).
     */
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

    /**
     * Which build daemons {@code axiom run --stop-build-daemons} stops and which it leaves alone.
     *
     * @param spared daemons this process runs under (axiom started from a Gradle {@code Exec}
     *     task has a Gradle daemon or a Gradle client JVM among its ancestors), the Gradle workers
     *     of such a build, and, inside such a build, every Kotlin daemon (the build may be using it)
     * @param otherJobs daemons of another user or another job: on a self-hosted machine that
     *     runs several CI runners, those are other builds' daemons
     */
    public record DaemonStopPlan(List<BuildDaemon> stop, List<BuildDaemon> spared, List<BuildDaemon> otherJobs) {
        public DaemonStopPlan(List<BuildDaemon> stop, List<BuildDaemon> spared) {
            this(stop, spared, List.of());
        }
    }

    /** Main classes of a Gradle client JVM, which runs the build itself under {@code --no-daemon}. */
    private static final String[] GRADLE_CLIENT_MAINS = {
        "org.gradle.wrapper.GradleWrapperMain", "org.gradle.launcher.GradleMain", "org.gradle.launcher.Main",
    };

    /**
     * Decides which of the {@code found} daemons may be stopped. Never this process, never one
     * of its ancestors, and never a process whose parent is a build daemon among those
     * ancestors. Pure: {@code parentOf} gives a process's parent pid, or null if it has none or
     * it cannot be seen.
     */
    public static DaemonStopPlan planDaemonStop(
            List<BuildDaemon> found, long selfPid, java.util.function.LongFunction<Long> parentOf) {
        return planDaemonStop(found, selfPid, parentOf, pid -> false, pid -> true);
    }

    /**
     * {@link #planDaemonStop(List, long, java.util.function.LongFunction)}, also sparing what
     * belongs to a Gradle client JVM among the ancestors ({@code isGradleClient}: a build run with
     * {@code --no-daemon}) and leaving alone every daemon {@code sameJob} says is another job's.
     * When this process runs inside a Gradle build, Kotlin daemons are spared as well: they are
     * shared and their parent says nothing about which build is using them.
     */
    public static DaemonStopPlan planDaemonStop(
            List<BuildDaemon> found, long selfPid, java.util.function.LongFunction<Long> parentOf,
            java.util.function.LongPredicate isGradleClient, java.util.function.LongPredicate sameJob) {
        Set<Long> ancestors = new HashSet<>();
        ancestors.add(selfPid);
        Long p = parentOf.apply(selfPid);
        // The chain ends at init; the bound guards against a cycle from pid reuse
        for (int depth = 0; p != null && depth < 4096 && ancestors.add(p); depth++) {
            p = parentOf.apply(p);
        }
        Set<Long> ancestorBuilds = new HashSet<>();
        for (BuildDaemon d : found) {
            if (ancestors.contains(d.pid())) ancestorBuilds.add(d.pid());
        }
        for (long a : ancestors) {
            if (a != selfPid && isGradleClient.test(a)) ancestorBuilds.add(a);
        }
        boolean insideABuild = !ancestorBuilds.isEmpty();
        List<BuildDaemon> stop = new ArrayList<>();
        List<BuildDaemon> spared = new ArrayList<>();
        List<BuildDaemon> otherJobs = new ArrayList<>();
        for (BuildDaemon d : found) {
            Long parent = ancestors.contains(d.pid()) ? null : parentOf.apply(d.pid());
            if (ancestors.contains(d.pid()) || (parent != null && ancestorBuilds.contains(parent))
                    || (insideABuild && "Kotlin daemon".equals(d.kind()))) {
                spared.add(d);
            } else if (!sameJob.test(d.pid())) {
                otherJobs.add(d);
            } else {
                stop.add(d);
            }
        }
        return new DaemonStopPlan(List.copyOf(stop), List.copyOf(spared), List.copyOf(otherJobs));
    }

    /** The parent pid of a live process, or null. */
    private static Long parentPid(long pid) {
        try {
            return ProcessHandle.of(pid).flatMap(ProcessHandle::parent).map(ProcessHandle::pid).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * What stopping daemons did.
     *
     * @param stopped daemons that are gone, whether they ended on SIGTERM or had to be killed
     * @param killed the part of {@code stopped} that did not end within the grace period and
     *     was killed (SIGKILL)
     * @param alive daemons that are still running after all that
     */
    public record DaemonStopResult(
            List<BuildDaemon> stopped, List<BuildDaemon> killed, List<BuildDaemon> alive, List<BuildDaemon> spared,
            List<BuildDaemon> otherJobs) {
        public DaemonStopResult(
                List<BuildDaemon> stopped, List<BuildDaemon> killed, List<BuildDaemon> alive, List<BuildDaemon> spared) {
            this(stopped, killed, alive, spared, List.of());
        }
    }

    /**
     * Stops the Gradle daemons, Kotlin compile daemons and Gradle worker processes that are
     * running now ({@link #findBuildDaemons}), except those {@link #planDaemonStop} spares.
     */
    public static DaemonStopResult stopBuildDaemons(long graceMillis) {
        long self = ProcessHandle.current().pid();
        String selfUser = ProcessHandle.current().info().user().orElse(null);
        Path proc = Path.of("/proc");
        boolean linux = Files.isDirectory(proc);
        String selfCgroup = linux ? cgroupOf(proc, self) : null;
        // On Linux a cgroup that cannot be read leaves nothing provably this job's
        boolean canTell = !linux || selfCgroup != null;
        DaemonStopPlan plan = planDaemonStop(findBuildDaemons(), self, AxiomRunner::parentPid,
                AxiomRunner::isGradleClient,
                pid -> canTell && sameJob(selfUser, userOf(pid), selfCgroup, linux ? cgroupOf(proc, pid) : null));
        DaemonStopResult r = stopProcesses(plan.stop(), graceMillis);
        return new DaemonStopResult(r.stopped(), r.killed(), r.alive(), plan.spared(), plan.otherJobs());
    }

    /**
     * Whether a daemon belongs to the job this process is part of: the same user and, where
     * cgroups can be read (Linux), the same cgroup. A CI runner puts a job's processes in its
     * own cgroup (a systemd unit, a container), so a daemon in another cgroup is another
     * runner's. Anything that cannot be told is not this job's: stopping another build's
     * daemon fails that build.
     *
     * @param selfCgroup the contents of {@code /proc/self/cgroup}, or null where there is none (not Linux)
     * @param otherCgroup the daemon's, or null if it cannot be read
     */
    public static boolean sameJob(String selfUser, String otherUser, String selfCgroup, String otherCgroup) {
        if (selfUser == null || !selfUser.equals(otherUser)) return false;
        if (selfCgroup == null) return true;
        return selfCgroup.equals(otherCgroup);
    }

    private static String userOf(long pid) {
        try {
            return ProcessHandle.of(pid).flatMap(ph -> ph.info().user()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The contents of {@code /proc/<pid>/cgroup}, or null if it cannot be read. */
    static String cgroupOf(Path procRoot, long pid) {
        try {
            return Files.readString(procRoot.resolve(Long.toString(pid)).resolve("cgroup"), StandardCharsets.UTF_8).strip();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean isGradleClient(long pid) {
        try {
            String[] args = ProcessHandle.of(pid).flatMap(ph -> ph.info().arguments()).orElse(null);
            if (args == null) return false;
            for (String a : args) {
                for (String main : GRADLE_CLIENT_MAINS) {
                    if (a.equals(main)) return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether a process has ended and its memory is free. A daemon that was stopped but whose
     * parent does not reap it (an orphan under a PID 1 that is not an init, as in many
     * containers) stays a zombie, which {@link ProcessHandle#isAlive} counts as alive.
     */
    static boolean hasEnded(ProcessHandle ph, Path procRoot) {
        if (!ph.isAlive()) return true;
        return isZombie(procRoot, ph.pid());
    }

    /**
     * {@code Z} (zombie) or {@code X} (dead) in {@code /proc/<pid>/stat}, with no thread left
     * but the one that holds the entry.
     *
     * <p>The state in that file is the main thread's. When a JVM exits it turns {@code Z}
     * within milliseconds, while the other threads are still exiting, and the memory is only
     * free once the last of them is gone: measured on a 4 GiB JVM, {@code Z} showed 9 ms after
     * SIGTERM and the memory came back 90 ms later, and a Gradle daemon with a 19 GiB heap takes
     * longer. Counting the early {@code Z} as ended had the available memory measured, and the
     * workers sized, before the daemon's memory was back.
     */
    public static boolean isZombie(Path procRoot, long pid) {
        String stat;
        try {
            stat = Files.readString(procRoot.resolve(Long.toString(pid)).resolve("stat"), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return false;
        }
        // "pid (comm) S ...": the command may hold spaces and parentheses, the state follows the last ')'
        int close = stat.lastIndexOf(')');
        if (close < 0 || close + 2 >= stat.length()) return false;
        String[] fields = stat.substring(close + 2).trim().split(" ");
        if (!fields[0].equals("Z") && !fields[0].equals("X")) return false;
        // num_threads is the 20th field of the line, the 18th from the state on
        return fields.length <= STAT_NUM_THREADS || parseLongOr(fields[STAT_NUM_THREADS], 1L) <= 1L;
    }

    /** Index of {@code num_threads} in {@code /proc/<pid>/stat}, counted from the state field. */
    private static final int STAT_NUM_THREADS = 17;

    /**
     * Asks each process to end (SIGTERM: a Gradle daemon then shuts down cleanly), waits up to
     * {@code graceMillis} for all of them, and kills what is left (SIGKILL).
     */
    public static DaemonStopResult stopProcesses(List<BuildDaemon> daemons, long graceMillis) {
        Map<BuildDaemon, ProcessHandle> handles = new LinkedHashMap<>();
        List<BuildDaemon> stopped = new ArrayList<>();
        for (BuildDaemon d : daemons) {
            ProcessHandle ph = ProcessHandle.of(d.pid()).orElse(null);
            if (ph == null || hasEnded(ph, PROC)) {
                stopped.add(d);
                continue;
            }
            try {
                ph.destroy();
            } catch (RuntimeException e) {
                // not ours to stop (another user): it is reported as still alive below
            }
            handles.put(d, ph);
        }
        waitForExit(handles.values(), graceMillis);
        List<BuildDaemon> killed = new ArrayList<>();
        for (Map.Entry<BuildDaemon, ProcessHandle> e : handles.entrySet()) {
            if (hasEnded(e.getValue(), PROC)) continue;
            try {
                e.getValue().destroyForcibly();
                killed.add(e.getKey());
            } catch (RuntimeException ignored) {
                // reported as still alive below
            }
        }
        if (!killed.isEmpty()) waitForExit(handles.values(), 5_000L);
        List<BuildDaemon> alive = new ArrayList<>();
        for (Map.Entry<BuildDaemon, ProcessHandle> e : handles.entrySet()) {
            if (hasEnded(e.getValue(), PROC)) stopped.add(e.getKey());
            else alive.add(e.getKey());
        }
        killed.removeAll(alive);
        return new DaemonStopResult(List.copyOf(stopped), List.copyOf(killed), List.copyOf(alive), List.of());
    }

    private static final Path PROC = Path.of("/proc");

    /** Polls until every process has ended ({@link #hasEnded}: zombies count) or the time is up. */
    private static void waitForExit(java.util.Collection<ProcessHandle> handles, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (true) {
            boolean allEnded = true;
            for (ProcessHandle ph : handles) {
                if (!hasEnded(ph, PROC)) {
                    allEnded = false;
                    break;
                }
            }
            if (allEnded || System.nanoTime() >= deadline) return;
            try {
                // One small file per process: a short interval costs nothing and the run starts sooner
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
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
     * to what the budget can hold at all. When it was not given, the run may raise it once it
     * knows how many normal workers it needs ({@link MemoryPlan#withHeavyRoom}); this method
     * records that in the system property {@value MemoryPlan#HEAVY_AUTO_PROPERTY}, next to
     * the properties the caller sets from the result.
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
        // A heavy heap that was asked for is used as given; the default may grow with the room a run leaves
        System.setProperty(MemoryPlan.HEAVY_AUTO_PROPERTY, Boolean.toString(explicitHeavyHeap == null));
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

        /**
         * {@code true} when the heavy heap is the default and may grow with the room a run
         * leaves ({@link #withHeavyRoom}); {@code false} or absent when it was asked for.
         */
        static final String HEAVY_AUTO_PROPERTY = "axiom.worker.heavy.auto";
        /** The most a default heavy heap grows to: past it, more heap mostly means longer full collections. */
        static final String MAX_AUTO_HEAVY_HEAP = "8g";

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
            long totalMb = Math.max((long) workers * normalMb, (heavyBytes + heavyNonHeapBytes(heavyBytes) + MIB - 1L) / MIB);
            if (budgetBytes > 0L) totalMb = Math.max(totalMb, budgetBytes / MIB);
            return new MemoryPlan(heapBytes, heavyHeap, heavyBytes, normalMb, (int) Math.min(Integer.MAX_VALUE, totalMb));
        }

        /** Heap for a heavy class of a module whose Gradle test task asks for {@code moduleMaxHeap}. */
        String heavyHeapFor(String moduleMaxHeap) {
            long wanted = Math.max(heavyBytes, parseMemorySize(moduleMaxHeap));
            long cap = largestHeavyHeapIn((long) totalMb * MIB);
            if (wanted > cap) wanted = cap / MIB * MIB;
            return wanted == heavyBytes ? heavyHeap : (wanted / MIB) + "m";
        }

        int permitsFor(String heap) {
            return (int) Math.min(totalMb, (parseMemorySize(heap) + WORKER_NON_HEAP_BYTES) / MIB);
        }

        /** Permits a heavy worker with this heap holds: its heap and its larger outside memory ({@link #heavyNonHeapBytes}). */
        int heavyPermitsFor(String heap) {
            long bytes = parseMemorySize(heap);
            return (int) Math.min(totalMb, (bytes + heavyNonHeapBytes(bytes)) / MIB);
        }

        /**
         * This plan with a larger heavy heap when the run leaves room for one. A selection of
         * one ArchUnit class and a few chunks of other tests needs a few normal workers, and
         * the rest of the budget would sit unused while the ArchUnit class runs close to its
         * limit. What is left of the budget after {@code normalWorkers} normal workers is shared
         * by the heavy classes that can run at once, and each gets that much heap (down to a
         * multiple of 64 MiB, at most {@value #MAX_AUTO_HEAVY_HEAP}) if it is more than it has.
         * The heavy heap never shrinks, and with the budget unknown nothing changes.
         *
         * <p>The permits stay what they were: a heavy worker still holds permits for its whole
         * heap, and since the heap fits next to the normal workers, none of them has to stop
         * to make room for it unless memory got short in the meantime.
         *
         * @param normalWorkers normal workers that can be alive while the heavy classes run
         * @param heavyClasses heavy classes that can run at the same time
         * @param budgetBytes memory all workers together may use, or {@code <= 0} if unknown
         */
        MemoryPlan withHeavyRoom(int normalWorkers, int heavyClasses, long budgetBytes) {
            if (budgetBytes <= 0L || heavyClasses <= 0) return this;
            long roomMb = Math.min(budgetBytes / MIB, totalMb) - (long) Math.max(0, normalWorkers) * normalMb;
            long perClassBytes = roomMb / heavyClasses * MIB;
            if (perClassBytes <= WORKER_NON_HEAP_BYTES) return this;
            long heapMb = Math.min(parseMemorySize(MAX_AUTO_HEAVY_HEAP), largestHeavyHeapIn(perClassBytes)) / MIB / 64L * 64L;
            if (heapMb * MIB <= heavyBytes) return this;
            String heap = heapMb % 1024L == 0L ? (heapMb / 1024L) + "g" : heapMb + "m";
            return new MemoryPlan(heapBytes, heap, heapMb * MIB, normalMb, totalMb);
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

    /**
     * Out-of-memory counters and peak usage of the cgroup this process runs in, read at the
     * start and at the end of {@code axiom run}: a CI runner that is lost without logs most
     * often was out of memory, and these counters say whether that happened.
     *
     * @param version {@code v2}, {@code v1}, or {@code none} when only the system-wide counter
     *     could be read
     * @param limitBytes the memory limit of that cgroup, or -1 if it has none
     * @param peakBytes the most memory the cgroup has held since it was created ({@code
     *     memory.peak}, Linux 5.19+; v1 {@code memory.max_usage_in_bytes}), or -1
     * @param oomEvents times the cgroup hit its limit and the OOM killer was invoked (v2 only), or -1
     * @param oomKills processes of the cgroup the OOM killer ended, or -1
     * @param systemOomKills processes the OOM killer ended on the whole machine ({@code
     *     /proc/vmstat}), or -1
     */
    public record CgroupMemory(
            String version, long limitBytes, long peakBytes, long oomEvents, long oomKills, long systemOomKills) {}

    /** {@link #readCgroupMemory} for this machine; null anywhere but Linux. */
    public static CgroupMemory cgroupMemory() {
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) return null;
        return readCgroupMemory(Path.of("/proc"), Path.of("/sys/fs/cgroup"));
    }

    /**
     * Reads the OOM counters and peak of this process's memory cgroup under the given roots;
     * null if nothing can be read. The cgroup is the nearest one, from this process's own up
     * to the root, that has a memory limit (where an OOM kill would be counted); without any
     * limit, the nearest that has the counters at all.
     */
    public static CgroupMemory readCgroupMemory(Path procRoot, Path cgroupRoot) {
        long systemKills = -1L;
        for (String line : readLines(procRoot.resolve("vmstat"))) {
            if (line.startsWith("oom_kill ")) systemKills = parseLongOr(line.substring(9), -1L);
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
            String counters = v2 ? "memory.events" : "memory.oom_control";
            Path withCounters = null;
            Path withLimit = null;
            for (Path d = dir; d != null && d.startsWith(root); d = d.getParent()) {
                if (Files.isRegularFile(d.resolve(counters))) {
                    if (withCounters == null) withCounters = d;
                    if (cgroupLimit(d, v2) > 0L) {
                        withLimit = d;
                        break;
                    }
                }
                if (d.equals(root)) break;
            }
            Path chosen = withLimit != null ? withLimit : withCounters;
            // In a hybrid layout the v2 hierarchy has no memory controller: try the next line
            if (chosen == null) continue;
            long oom = -1L;
            long oomKill = -1L;
            for (String c : readLines(chosen.resolve(counters))) {
                String[] kv = c.trim().split("\\s+");
                if (kv.length != 2) continue;
                if (kv[0].equals("oom_kill")) oomKill = parseLongOr(kv[1], -1L);
                if (v2 && kv[0].equals("oom")) oom = parseLongOr(kv[1], -1L);
            }
            long peak = parseLongOr(firstLine(chosen.resolve(v2 ? "memory.peak" : "memory.max_usage_in_bytes")), -1L);
            return new CgroupMemory(v2 ? "v2" : "v1", cgroupLimit(chosen, v2), peak, oom, oomKill, systemKills);
        }
        return systemKills >= 0L ? new CgroupMemory("none", -1L, -1L, -1L, -1L, systemKills) : null;
    }

    /** The memory limit of one cgroup directory, or -1 for none ({@code max}, or v1's near-2^63). */
    private static long cgroupLimit(Path dir, boolean v2) {
        long limit = parseLongOr(firstLine(dir.resolve(v2 ? "memory.max" : "memory.limit_in_bytes")), -1L);
        return limit <= 0L || limit > (1L << 60) ? -1L : limit;
    }

    /**
     * The line {@code axiom run} prints at its end about the memory cgroup, or null if there is
     * nothing to say (not Linux). It starts with {@code WARNING} when processes were OOM-killed
     * during the run.
     */
    public static String describeCgroupMemory(CgroupMemory start, CgroupMemory end) {
        if (end == null) return null;
        long kills = delta(start == null ? -1L : start.oomKills(), end.oomKills());
        long events = delta(start == null ? -1L : start.oomEvents(), end.oomEvents());
        long systemKills = delta(start == null ? -1L : start.systemOomKills(), end.systemOomKills());
        StringBuilder sb = new StringBuilder();
        sb.append("cgroup ").append(end.version()).append(": ");
        sb.append(kills < 0L ? "OOM kills unknown" : kills + " OOM kill(s) during the run");
        if (events > 0L) sb.append(" (limit reached ").append(events).append(" time(s))");
        if (systemKills > 0L) {
            sb.append(", ").append(systemKills).append(" system-wide");
            // In a container /proc/vmstat counts the whole host: other jobs' kills show up there
            if (kills >= 0L && "v2".equals(end.version())) sb.append(" (other cgroups count there too)");
        }
        if (end.peakBytes() > 0L) {
            sb.append(String.format(java.util.Locale.ROOT, ", peak %.1f GiB", end.peakBytes() / (double) GIB));
            if (start != null && start.peakBytes() > 0L && start.peakBytes() < end.peakBytes()) {
                sb.append(String.format(java.util.Locale.ROOT, " (%.1f GiB before the run)", start.peakBytes() / (double) GIB));
            }
        } else {
            sb.append(", peak unknown");
        }
        sb.append(end.limitBytes() > 0L
                ? String.format(java.util.Locale.ROOT, ", limit %.1f GiB", end.limitBytes() / (double) GIB)
                : ", no limit");
        // The job's own cgroup counter, when it can be read, is what says this run lost processes.
        // Only on v2 does it count the whole subtree; a v1 counter (of an ancestor with the limit)
        // misses kills in the cgroups below it, so the system-wide count still warns there.
        boolean hierarchical = "v2".equals(end.version());
        if (kills > 0L || (systemKills > 0L && (kills < 0L || !hierarchical))) {
            return "WARNING: processes were killed for lack of memory during this run (" + sb
                    + "). A worker that died with exit code 137 was one of them; lower --max-workers or set --memory-budget.";
        }
        return "Memory " + sb;
    }

    /** How much a counter grew, or -1 if it cannot be told. */
    private static long delta(long before, long after) {
        if (after < 0L) return -1L;
        return before < 0L ? -1L : Math.max(0L, after - before);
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
        Map<String, ParsedEnvSidecar> envSidecars = readEnvSidecar(Path.of(manifestFile.toString() + ".env"));
        Map<String, ModuleClasspath> rowsByTask = new LinkedHashMap<>();
        // Shared classpath entries repeat across every module row: stat each unique path once.
        Map<String, URL> entryUrlCache = new HashMap<>(2048);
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
            List<String> missing = new ArrayList<>();
            for (String e : entries) {
                if (e.isBlank()) continue;
                URL cachedUrl;
                if (entryUrlCache.containsKey(e)) {
                    cachedUrl = entryUrlCache.get(e);
                } else {
                    File f = new File(e);
                    cachedUrl = f.exists() ? f.toURI().toURL() : null;
                    entryUrlCache.put(e, cachedUrl);
                }
                if (cachedUrl != null) {
                    urls.add(cachedUrl);
                    raw.add(e);
                } else if (e.endsWith(".jar") || e.endsWith(".zip") || e.endsWith(".aar")) {
                    missing.add(e);
                }
            }
            String maxHeap = parts.length >= 6 ? parts[5].trim() : "";
            Launch launch = parts.length >= 7 ? Launch.decode(parts[6]) : Launch.NONE;
            String rowId = mod + "\t" + task + "\t" + modDir;
            if (raw.isEmpty()) {
                // Never let a stale earlier row for the same task survive an appended empty export
                rowsByTask.remove(rowId);
                continue;
            }
            EnvOverrides envOverrides = EnvOverrides.NONE;
            if (launch.envOverridesHash() != null && !launch.envOverridesHash().isBlank()) {
                ParsedEnvSidecar sc = envSidecars.get(rowId);
                if (sc != null && launch.envOverridesHash().equals(sc.computedDigest())) {
                    envOverrides = new EnvOverrides(sc.set(), sc.unset(), false);
                } else {
                    envOverrides = EnvOverrides.MISSING;
                }
            }
            // The same project path in two builds of a composite is two rows; the same row twice is an appended export
            rowsByTask.put(rowId, new ModuleClasspath(
                    mod, task, modDir, urls, raw, sysProps, maxHeap, launch, mod, List.copyOf(missing), envOverrides));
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

    /** Returns verified {@code rowId -> computedDigest} from a local {@code .env} sidecar file. */
    public static Map<String, String> readEnvSidecarDigests(Path sidecar) {
        Map<String, ParsedEnvSidecar> parsed = readEnvSidecar(sidecar);
        if (parsed.isEmpty()) return Map.of();
        Map<String, String> out = new HashMap<>(parsed.size() * 2);
        parsed.forEach((k, v) -> out.put(k, v.computedDigest()));
        return out;
    }

    private record ParsedEnvSidecar(String computedDigest, Map<String, String> set, Set<String> unset) {}

    private static Map<String, ParsedEnvSidecar> readEnvSidecar(Path sidecar) {
        if (!Files.isRegularFile(sidecar)) return Map.of();
        Map<String, ParsedEnvSidecar> out = new HashMap<>();
        try {
            Base64.Decoder dec = Base64.getDecoder();
            for (String line : Files.readAllLines(sidecar, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length < 5) continue;
                String mod = parts[0];
                String task = parts[1];
                Path modDir = parts[2].isBlank() ? null : Path.of(parts[2]);
                String rowId = mod + "\t" + task + "\t" + modDir;
                String payload = new String(dec.decode(parts[4].trim()), StandardCharsets.UTF_8);
                Map<String, String> setMap = new TreeMap<>();
                Set<String> unsetSet = new java.util.TreeSet<>();
                boolean conflict = false;
                for (String entry : payload.split("\n")) {
                    if (entry.isBlank()) continue;
                    String[] ep = entry.split("\t", -1);
                    if ("SET".equals(ep[0]) && ep.length >= 3) {
                        String k = new String(dec.decode(ep[1]), StandardCharsets.UTF_8);
                        String v = new String(dec.decode(ep[2]), StandardCharsets.UTF_8);
                        if (unsetSet.contains(k) || setMap.containsKey(k)) {
                            conflict = true;
                            break;
                        }
                        setMap.put(k, v);
                    } else if ("UNSET".equals(ep[0]) && ep.length >= 2) {
                        String k = new String(dec.decode(ep[1]), StandardCharsets.UTF_8);
                        if (setMap.containsKey(k) || !unsetSet.add(k)) {
                            conflict = true;
                            break;
                        }
                    } else {
                        conflict = true;
                        break;
                    }
                }
                if (conflict) {
                    out.remove(rowId);
                    continue;
                }
                String computed = computeEnvOverridesDigest(setMap, unsetSet);
                out.put(rowId, new ParsedEnvSidecar(computed, Collections.unmodifiableMap(setMap), Collections.unmodifiableSet(unsetSet)));
            }
        } catch (IOException | IllegalArgumentException ignored) {
        }
        return out;
    }

    /** Computes the exact 32-hex SHA-256 digest matching {@code axiom-export.init.gradle.kts}. */
    public static String computeEnvOverridesDigest(Map<String, String> setMap, Set<String> unsetSet) {
        TreeMap<String, String> all = new TreeMap<>();
        for (Map.Entry<String, String> e : setMap.entrySet()) {
            all.put(e.getKey(), "SET:" + (e.getValue() == null ? "" : e.getValue()));
        }
        for (String k : unsetSet) {
            all.put(k, "UNSET");
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (Map.Entry<String, String> e : all.entrySet()) {
                byte[] kb = e.getKey().getBytes(StandardCharsets.UTF_8);
                byte[] vb = e.getValue().getBytes(StandardCharsets.UTF_8);
                md.update(Integer.toString(kb.length).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(kb);
                md.update((byte) '=');
                md.update(Integer.toString(vb.length).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(vb);
                md.update((byte) '\n');
            }
            byte[] d = md.digest();
            StringBuilder hex = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                hex.append(String.format("%02x", d[i]));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
     * Gradle's (Ant's) pattern match of {@code path} ('/'-separated, relative): {@code **} is any
     * number of directories, {@code *} and {@code ?} match within one name, and a pattern that
     * ends with '/' ends with {@code **}. Case-sensitive, as Gradle's default.
     */
    static boolean antMatches(String pattern, String path) {
        String p = pattern.replace('\\', '/');
        if (p.endsWith("/")) p = p + "**";
        // Empty names (a leading '/', "//") are dropped, as Gradle drops them
        String[] ps = java.util.Arrays.stream(p.split("/")).filter(x -> !x.isEmpty()).toArray(String[]::new);
        String[] fs = java.util.Arrays.stream(path.split("/")).filter(x -> !x.isEmpty()).toArray(String[]::new);
        return antMatches(ps, 0, fs, 0);
    }

    private static boolean antMatches(String[] ps, int pi, String[] fs, int fi) {
        if (pi == ps.length) return fi == fs.length;
        if (ps[pi].equals("**")) {
            for (int k = fi; k <= fs.length; k++) {
                if (antMatches(ps, pi + 1, fs, k)) return true;
            }
            return false;
        }
        return fi < fs.length && segmentMatches(ps[pi], 0, fs[fi], 0) && antMatches(ps, pi + 1, fs, fi + 1);
    }

    private static boolean segmentMatches(String p, int pi, String s, int si) {
        while (pi < p.length()) {
            char c = p.charAt(pi);
            if (c == '*') {
                for (int k = si; k <= s.length(); k++) {
                    if (segmentMatches(p, pi + 1, s, k)) return true;
                }
                return false;
            }
            if (si >= s.length() || (c != '?' && c != s.charAt(si))) return false;
            pi++;
            si++;
        }
        return si == s.length();
    }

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
        return indexTestClassRows(classpaths, null);
    }

    /**
     * {@link #indexTestClassRows(Map)}, and in {@code filteredOut} (when not null) every class,
     * nested ones by their own name, whose class file is in a row's test classes directories but
     * that no test task of the row's project runs by its exclude patterns, and that no row has:
     * Gradle does not run it either. A nested class that its own file's patterns let through,
     * while its outer class's do not, is indexed under its own name.
     */
    public static Map<String, List<ClassLocation>> indexTestClassRows(
            Map<String, ModuleClasspath> classpaths, Set<String> filteredOut) {
        return indexTestClassRowsInternal(classpaths, filteredOut, false);
    }

    /**
     * Like {@link #indexTestClassRows(Map)}, but also enforces each task's {@code include}
     * patterns so baseline task-membership discovery ({@code TMEM:}) does not treat a class
     * suppressed by {@code Test.include} as already runnable.
     */
    public static Map<String, List<ClassLocation>> indexTestClassRowsForMembership(
            Map<String, ModuleClasspath> classpaths) {
        return indexTestClassRowsInternal(classpaths, null, true);
    }

    private static Map<String, List<ClassLocation>> indexTestClassRowsInternal(
            Map<String, ModuleClasspath> classpaths, Set<String> filteredOut, boolean enforceIncludes) {
        List<ModuleClasspath> rows = new ArrayList<>(classpaths.values());
        // Each row is scanned on its own and the results are merged in manifest order, so the
        // outcome does not depend on which scan finishes first
        List<Set<String>> filteredPerRow = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) filteredPerRow.add(new HashSet<>());
        List<Map<String, Path>> perRow = java.util.stream.IntStream.range(0, rows.size()).parallel()
                .mapToObj(i -> testClassesOf(rows.get(i), filteredPerRow.get(i), enforceIncludes))
                .toList();
        Map<String, List<ClassLocation>> index = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).key();
            perRow.get(i).forEach((cls, file) ->
                    index.computeIfAbsent(cls, k -> new ArrayList<>(1)).add(new ClassLocation(key, file)));
        }
        if (filteredOut != null) {
            for (Set<String> f : filteredPerRow) {
                for (String cls : f) {
                    if (!index.containsKey(cls)) filteredOut.add(cls);
                }
            }
        }
        return index;
    }

    /** Effective test classes (FQCN -> .class file) of a single manifest row. */
    public static Map<String, Path> testClassFiles(ModuleClasspath row) {
        return testClassesOf(row, null, true);
    }

    /**
     * Combined test-class indices produced by a single parallel walk of every manifest row's
     * {@code testClassesDirs}: runner lookup index, membership discovery index, and excluded set.
     */
    public record TestClassIndexes(
            Map<String, List<ClassLocation>> runnerIndex,
            Map<String, List<ClassLocation>> membershipIndex,
            Set<String> filteredOut) {
        public static final TestClassIndexes EMPTY = new TestClassIndexes(Map.of(), Map.of(), Set.of());
    }

    /**
     * Builds {@link #indexTestClassRows(Map, Set)} and {@link #indexTestClassRowsForMembership(Map)}
     * together in one directory walk per manifest row.
     */
    public static TestClassIndexes indexTestClassRowsCombined(Map<String, ModuleClasspath> classpaths) {
        if (classpaths == null || classpaths.isEmpty()) return TestClassIndexes.EMPTY;
        List<ModuleClasspath> rows = new ArrayList<>(classpaths.values());
        record RowScan(Map<String, Path> runnerClasses, Map<String, Path> membershipClasses, Set<String> filtered) {}
        List<RowScan> perRow = rows.parallelStream()
                .map(row -> {
                    Map<String, Path> runClasses = new HashMap<>();
                    Map<String, Path> memClasses = new HashMap<>();
                    Set<String> filtered = new HashSet<>();
                    scanTestClassesOf(row, runClasses, memClasses, filtered);
                    return new RowScan(runClasses, memClasses, filtered);
                })
                .toList();
        Map<String, List<ClassLocation>> runnerIndex = new HashMap<>();
        Map<String, List<ClassLocation>> membershipIndex = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).key();
            RowScan scan = perRow.get(i);
            scan.runnerClasses().forEach((cls, file) ->
                    runnerIndex.computeIfAbsent(cls, k -> new ArrayList<>(1)).add(new ClassLocation(key, file)));
            scan.membershipClasses().forEach((cls, file) ->
                    membershipIndex.computeIfAbsent(cls, k -> new ArrayList<>(1)).add(new ClassLocation(key, file)));
        }
        Set<String> filteredOut = new java.util.TreeSet<>();
        for (RowScan scan : perRow) {
            for (String cls : scan.filtered()) {
                if (!runnerIndex.containsKey(cls)) filteredOut.add(cls);
            }
        }
        return new TestClassIndexes(runnerIndex, membershipIndex, filteredOut);
    }

    private static void scanTestClassesOf(
            ModuleClasspath row,
            Map<String, Path> runnerClasses,
            Map<String, Path> membershipClasses,
            Set<String> filteredOut) {
        List<Path> roots = testClassRootsOf(row);
        Launch launch = row.launch();
        for (Path root : roots) {
            Map<String, String> relByName = new java.util.LinkedHashMap<>();
            Map<String, Path> fileByName = new HashMap<>();
            try (var stream = Files.walk(root)) {
                stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String rel = root.relativize(p).toString().replace(File.separatorChar, '/');
                    String fqcn = rel.substring(0, rel.length() - 6).replace('/', '.');
                    relByName.put(fqcn, rel);
                    fileByName.put(fqcn, p);
                });
            } catch (IOException | RuntimeException ignored) {
                continue;
            }
            relByName.forEach((fqcn, rel) -> {
                String outer = outerClassName(fqcn);
                boolean nested = !outer.equals(fqcn);
                String outerRel = relByName.get(outer);
                Path file = fileByName.get(fqcn);

                // Runner index (excludes only)
                boolean outerAllowedRun = outerRel != null && launch.patternsAllow(outerRel);
                boolean allowedRun = launch.patternsAllow(rel);
                if (allowedRun) {
                    if (!nested || (outerRel != null && !outerAllowedRun)) {
                        runnerClasses.putIfAbsent(fqcn, file);
                    }
                } else if (launch.noTaskOfTheProjectRuns(rel)) {
                    filteredOut.add(fqcn);
                }

                // Membership index (includes + excludes, keeping nested classes of allowed outers)
                boolean outerAllowedMem = outerRel != null && launch.patternsAllowIncludeAndExclude(outerRel);
                boolean allowedMem = launch.patternsAllowIncludeAndExclude(rel);
                if (nested && !allowedMem && outerAllowedMem) {
                    allowedMem = true;
                }
                if (allowedMem) {
                    membershipClasses.putIfAbsent(fqcn, file);
                }
            });
        }
    }

    private static List<Path> testClassRootsOf(ModuleClasspath row) {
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
        return roots;
    }

    private static Map<String, Path> testClassesOf(
            ModuleClasspath row, Set<String> filteredOut, boolean enforceIncludes) {
        List<Path> roots = testClassRootsOf(row);
        Map<String, Path> classes = new HashMap<>();
        Launch launch = row.launch();
        for (Path root : roots) {
            // Gradle matches every class file against the task's patterns on its own path, nested
            // ones included: a nested class can run while its outer class is left out
            Map<String, String> relByName = new java.util.LinkedHashMap<>();
            Map<String, Path> fileByName = new HashMap<>();
            try (var stream = Files.walk(root)) {
                stream.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                    String rel = root.relativize(p).toString().replace(File.separatorChar, '/');
                    String fqcn = rel.substring(0, rel.length() - 6).replace('/', '.');
                    relByName.put(fqcn, rel);
                    fileByName.put(fqcn, p);
                });
            } catch (IOException | RuntimeException ignored) {
                // an unreadable directory has no tests to offer
                continue;
            }
            relByName.forEach((fqcn, rel) -> {
                String outer = outerClassName(fqcn);
                boolean nested = !outer.equals(fqcn);
                String outerRel = relByName.get(outer);
                boolean outerAllowed = outerRel != null
                        && (enforceIncludes ? launch.patternsAllowIncludeAndExclude(outerRel) : launch.patternsAllow(outerRel));
                boolean allowed = enforceIncludes ? launch.patternsAllowIncludeAndExclude(rel) : launch.patternsAllow(rel);
                if (enforceIncludes && nested && !allowed && outerAllowed) {
                    // JUnit Jupiter (@Nested) and JUnit 4 (Enclosed) discover nested test classes
                    // reflectively from their allowed outer class even when Gradle's file include/exclude
                    // patterns (such as exclude '**/*$*.class' or include '**/OuterTest.class') do not
                    // match the nested class file directly.
                    allowed = true;
                }
                if (allowed) {
                    // For runner lookup, a nested class is found next to its outer class unless the
                    // outer one is left out; for membership indexing (enforceIncludes), keep every
                    // allowed nested class (e.g. Jupiter @Nested, JUnit 4 Enclosed) explicitly.
                    if (enforceIncludes || !nested || (outerRel != null && !outerAllowed)) {
                        classes.putIfAbsent(fqcn, fileByName.get(fqcn));
                    }
                } else if (!enforceIncludes && launch.noTaskOfTheProjectRuns(rel)) {
                    filteredOut.add(fqcn);
                }
                // Otherwise another test task of the project may run it: it stays unknown, and a
                // requested test of it is one that axiom cannot run
            });
        }
        return classes;
    }

    /** The top-level class of {@code className}: the part before the first '$'. */
    public static String outerClassName(String className) {
        int dollar = className.indexOf('$');
        return dollar > 0 ? className.substring(0, dollar) : className;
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
    public static boolean needsLargeHeap(Path classFile) {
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

    /**
     * Which tests of a run one CI job takes ({@code axiom run --lane}). A heavy class (one that
     * {@link #needsLargeHeap} says needs the large heap: it uses ArchUnit) can take minutes on
     * its own worker and then sets the wall time of the whole job; with lanes, one job runs the
     * fast lane and a parallel job runs the heavy lane, and together they run exactly what
     * {@code all} runs.
     */
    public enum Lane {
        ALL, FAST, HEAVY;

        /** {@code all}, {@code fast} or {@code heavy}, in any case; blank means {@code all}. */
        public static Lane parse(String text) {
            if (text == null || text.isBlank()) return ALL;
            for (Lane l : values()) {
                if (l.label().equalsIgnoreCase(text.trim())) return l;
            }
            throw new IllegalArgumentException("--lane expects all, fast or heavy, got: " + text);
        }

        public String label() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** The system property {@code axiom run --lane} sets; {@link #run} reads it. */
    public static final String LANE_PROPERTY = "axiom.runner.lane";

    /** The lane {@link #run} takes: {@link #LANE_PROPERTY}, {@code all} if unset. */
    public static Lane requestedLane() {
        return Lane.parse(System.getProperty(LANE_PROPERTY, "all"));
    }

    /**
     * Whether a class is a heavy class in any row that has it. {@code axiom select} uses this for
     * its heavy report and {@code --heavy-out}; it matches what {@code --lane heavy} runs.
     */
    public static boolean inHeavyClass(Map<String, List<ClassLocation>> index, String className) {
        for (ClassLocation loc : locateAll(index, className)) {
            if (needsLargeHeap(loc.classFile())) return true;
        }
        return false;
    }

    /**
     * The tests of a run split into the two lanes. A class is heavy or not in each row on its
     * own (that row's class file is what is read), exactly as the forked run decides which
     * classes go to the heavy worker.
     *
     * @param fastTests tests of the fast lane, counted once per row they run in
     * @param heavyClasses names of the heavy classes, sorted
     */
    record LaneSplit(
            Map<String, List<TestSpec>> fast, Map<String, List<TestSpec>> heavy,
            int fastTests, int heavyTests, Set<String> heavyClasses) {}

    static LaneSplit splitByLane(Map<String, List<TestSpec>> byModule, Map<String, List<ClassLocation>> classIndex) {
        Map<String, List<TestSpec>> fast = new TreeMap<>();
        Map<String, List<TestSpec>> heavy = new TreeMap<>();
        Set<String> heavyClasses = new java.util.TreeSet<>();
        Map<String, Boolean> heavyInRow = new HashMap<>();
        int fastTests = 0;
        int heavyTests = 0;
        for (Map.Entry<String, List<TestSpec>> e : byModule.entrySet()) {
            String row = e.getKey();
            for (TestSpec spec : e.getValue()) {
                boolean isHeavy = heavyInRow.computeIfAbsent(row + "\t" + spec.className(), k -> {
                    for (ClassLocation loc : locateAll(classIndex, spec.className())) {
                        if (loc.moduleId().equals(row)) return needsLargeHeap(loc.classFile());
                    }
                    return false;
                });
                if (isHeavy) {
                    heavy.computeIfAbsent(row, k -> new ArrayList<>()).add(spec);
                    heavyClasses.add(spec.className());
                    heavyTests++;
                } else {
                    fast.computeIfAbsent(row, k -> new ArrayList<>()).add(spec);
                    fastTests++;
                }
            }
        }
        return new LaneSplit(fast, heavy, fastTests, heavyTests, heavyClasses);
    }

    /** Up to {@code max} names, then how many more there are. */
    public static String sampleOf(java.util.Collection<String> names, int max) {
        List<String> list = new ArrayList<>(names);
        if (list.size() <= max) return String.join(", ", list);
        return String.join(", ", list.subList(0, max)) + " (+" + (list.size() - max) + " more)";
    }

    /**
     * Runs the requested tests of the lane {@link #requestedLane} names. A request that matches
     * no class at all fails before the lane is applied; a lane that is empty afterwards is not
     * an error, it just has nothing to do.
     */
    public static RunSummary run(
            Path manifestFile,
            List<String> testIds,
            Path goldenFile,
            int threads) throws Exception {
        long t0 = System.nanoTime();
        try (WarmPool pool = new WarmPool(manifestFile, goldenFile, threads, false, requestedLane())) {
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
                    inner.notes(),
                    inner.timeline(),
                    inner.skipped(),
                    inner.reconciliation());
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

        /** The tests as {@link TestExecution.Requested#parseRequest} reads them. */
        List<String> requests() {
            List<String> ids = new ArrayList<>(specs.size());
            for (TestSpec s : specs) ids.add(s.requested().request());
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

        /** Whether any chunk has not been handed out yet. */
        synchronized boolean hasPending() {
            for (java.util.ArrayDeque<ModuleChunk> queue : pending.values()) {
                if (!queue.isEmpty()) return true;
            }
            return false;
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
        private Map<String, ModuleClasspath> classpaths;
        private boolean reloadRequested;
        private final Map<String, Long> durations = new HashMap<>();
        private final List<String> allGoldenTests = new ArrayList<>();
        private Map<String, List<ClassLocation>> classIndex;
        /** Classes in a task's test classes directories that its include/exclude patterns leave out. */
        private final Set<String> filteredOut = new java.util.HashSet<>();
        private final int threads;
        /** Serves many requests (the daemon): start-up time counts for more than launch fidelity. */
        private final boolean warm;
        /** Which of the requested tests this pool runs ({@code axiom run --lane}); the daemon runs them all. */
        private final Lane lane;
        private final ExecutorService executor;
        private final WorkerLauncher launcher;
        private final List<URLClassLoader> allLoaders = Collections.synchronizedList(new ArrayList<>());
        private volatile ThreadLocal<LinkedHashMap<String, URLClassLoader>> workerLoaders =
                ThreadLocal.withInitial(this::newLruLoaderMap);

        WarmPool(Path manifestFile, Path goldenFile, int threads, boolean warm) throws IOException {
            this(manifestFile, goldenFile, threads, warm, Lane.ALL);
        }

        WarmPool(Path manifestFile, Path goldenFile, int threads, boolean warm, Lane lane) throws IOException {
            WorkerOptions options = NEXT_OPTIONS.get();
            NEXT_OPTIONS.remove();
            this.launcher = new WorkerLauncher(options, threads);
            this.manifestFile = manifestFile;
            this.warm = warm;
            this.lane = lane == null ? Lane.ALL : lane;
            this.classpaths = readManifest(manifestFile);
            if (classpaths.values().stream().anyMatch(row -> row.launch().isMaven())) {
                launcher.invalidate();
                throw new IllegalArgumentException("Axiomatic cannot run the tests of a Maven build itself. Run them in Maven with"
                        + " -Daxiom.selected.file, the file that axiomatic select --gradle-filter-out writes.");
            }
            if (goldenFile != null && Files.isRegularFile(goldenFile)) {
                // Only ids and durations. The atoms and witnesses of the store are of no use here,
                // and loading them costs this JVM hundreds of MB that it keeps while the workers run.
                for (Map.Entry<String, Long> e : AxiomMain.readTestDurations(goldenFile).entrySet()) {
                    durations.put(e.getKey(), e.getValue());
                    allGoldenTests.add(e.getKey());
                }
            }
            this.classIndex = indexTestClassRows(classpaths, filteredOut);
            this.threads = Math.max(1, threads);
            this.executor = Executors.newFixedThreadPool(this.threads);
        }

        /**
         * The loaders one thread keeps, most recently used last. A loader that is pushed out is
         * closed and let go of everywhere: as long as anything still refers to it, every class it
         * defined and all their static state stay in memory, and a daemon that is asked for one
         * module after another would keep them all.
         */
        private LinkedHashMap<String, URLClassLoader> newLruLoaderMap() {
            return new LinkedHashMap<>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, URLClassLoader> eldest) {
                    if (size() > MAX_LIVE_LOADERS_PER_THREAD) {
                        URLClassLoader gone = eldest.getValue();
                        try { gone.close(); } catch (IOException ignored) {}
                        allLoaders.remove(gone);
                        // This thread is the only one that ran tests through it
                        TestExecution.forget(gone);
                        return true;
                    }
                    return false;
                }
            };
        }

        public synchronized void invalidateClassLoaders() {
            reloadRequested = true;
            launcher.invalidate();
            closeAllLoaders();
            this.workerLoaders = ThreadLocal.withInitial(this::newLruLoaderMap);
        }

        public synchronized RunSummary execute(List<String> requestedIds) throws Exception {
            if (warm && launcher.options.needsForks()) {
                // A new export may switch SDK, toolchain, JVM properties, or the env sidecar.
                Map<String, ModuleClasspath> latest = readManifest(manifestFile);
                if (reloadRequested || !classpaths.equals(latest)) {
                    launcher.invalidate();
                    classpaths = latest;
                    filteredOut.clear();
                    classIndex = indexTestClassRows(classpaths, filteredOut);
                    reloadRequested = false;
                }
            }
            // A Mockito misuse report names the test that made it, which is often not the one that failed
            JunitXml xml = JunitXml.open(launcher.options.xml(), classpaths);
            RunSummary s;
            try {
                s = executeUnlabelled(requestedIds, xml);
            } catch (Exception e) {
                launcher.invalidate();
                if (xml != null) xml.abort(e);
                throw e;
            } finally {
                if (xml != null) xml.write();
            }
            boolean all = requestedIds.size() == 1 && "ALL".equalsIgnoreCase(requestedIds.get(0));
            // The tests of the run say which frames are tests and which are setup or helpers
            return MockitoMisuse.annotate(s, all ? allGoldenTests : requestedIds);
        }

        private RunSummary executeUnlabelled(List<String> requestedIds, JunitXml xml) throws Exception {
            InheritedNested nested = new InheritedNested(classIndex, classpaths);
            long tStart = System.nanoTime();
            List<String> testIds = requestedIds;
            if (testIds.size() == 1 && "ALL".equalsIgnoreCase(testIds.get(0))) {
                if (allGoldenTests.isEmpty()) {
                    // A golden store that a cache restore missed would otherwise run nothing and pass
                    throw new IllegalArgumentException("--tests ALL runs every test of the golden store (--golden), and there is"
                            + " none: no --golden was given, the file does not exist, or it holds no test. Pass --golden"
                            + " <golden.axg|.axb>, or name the tests with --tests @file / id,id.");
                }
                testIds = allGoldenTests;
            }
            Reconciliation rec = new Reconciliation();
            if (testIds.isEmpty()) {
                return new RunSummary(0, 0, 0, 0L, 0L, 0L, List.of()).withReconciliation(rec.report());
            }

            Map<String, List<TestSpec>> byModule = new TreeMap<>();
            int matchedCount = 0;
            int inSeveralRows = 0;
            List<String> unmatched = new ArrayList<>();
            List<String> leftOutByPatterns = new ArrayList<>();
            LAST_UNMATCHED.set(0);
            for (String rawId : testIds) {
                // An id listed twice runs once: the second line is accounted for as a duplicate
                if (!rec.add(rawId)) continue;
                TestSpec spec = parseTestSpec(rawId, durations.getOrDefault(rawId, 1_000L));
                List<ClassLocation> rows = spec == null ? List.of() : locateAll(classIndex, spec.className());
                // The tests of an inherited nested class run in the classes that inherit it, also in other rows
                Map<String, Map<String, Boolean>> hosts = spec == null || spec.uniqueId() != null || spec.methodName().isEmpty()
                        ? null : nested.hostsOf(spec.className());
                if (hosts != null && !hosts.isEmpty()) {
                    for (var row : hosts.entrySet()) {
                        List<TestSpec> specs = byModule.computeIfAbsent(row.getKey(), k -> new ArrayList<>());
                        row.getValue().forEach((host, inherits) -> specs.add(inherits ? spec.inheritedBy(host) : spec));
                    }
                    if (!nested.isComplete()) {
                        // A class file could not be read: this fails where no class runs the test
                        for (ClassLocation row : rows) {
                            if (!hosts.containsKey(row.moduleId())) {
                                byModule.computeIfAbsent(row.moduleId(), k -> new ArrayList<>()).add(spec);
                            }
                        }
                    }
                    if (hosts.size() > 1) inSeveralRows++;
                    matchedCount++;
                    continue;
                }
                if (rows.isEmpty()) {
                    if (spec != null && filteredOut.contains(spec.className())) {
                        // The test task's include/exclude patterns leave the class out: Gradle does not run it
                        leftOutByPatterns.add(rawId);
                        rec.notRun(rawId, Reconciliation.FILTERED_OUT,
                                "the include/exclude patterns of every test task with the class leave it out");
                    } else {
                        unmatched.add(rawId);
                        rec.notRun(rawId, spec == null ? Reconciliation.INVALID : Reconciliation.UNMATCHED,
                                spec == null ? "neither fqcn#method nor a JUnit Platform unique id"
                                        : "the class is on no module classpath of " + manifestFile.getFileName());
                    }
                    continue;
                }
                // The id does not say which test task recorded it, so it runs in every one that has the class
                for (ClassLocation row : rows) {
                    byModule.computeIfAbsent(row.moduleId(), k -> new ArrayList<>()).add(spec);
                }
                if (rows.size() > 1) inSeveralRows++;
                matchedCount++;
            }
            LAST_UNMATCHED.set(unmatched.size());
            if (!leftOutByPatterns.isEmpty()) {
                System.err.printf(
                        "[axiom-runner] %d of %d requested tests are in classes that the exclude patterns of every test"
                                + " task of their project leave out, so Gradle does not run them either; not run, e.g. %s%n",
                        leftOutByPatterns.size(), testIds.size(), leftOutByPatterns.subList(0, Math.min(3, leftOutByPatterns.size())));
                if (matchedCount == 0 && unmatched.isEmpty()) {
                    long ms = (System.nanoTime() - tStart) / 1_000_000L;
                    return new RunSummary(testIds.size(), 0, 0, 0L, 0L, ms, List.of()).withReconciliation(rec.report());
                }
            }
            if (xml != null && !unmatched.isEmpty() && (matchedCount == 0 || !launcher.options.allowUnmatched())) {
                xml.unmatched(unmatched);
            }
            if (!unmatched.isEmpty() && matchedCount > 0) {
                // `axiom run` fails on these unless --allow-unmatched (axiom select --manifest already
                // leaves out tests whose class was deleted): a requested test that did not run must
                // not pass a PR.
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
                throw new NothingMatchedException(rec.report(),
                        "[axiom-runner] ERROR: 0 of " + testIds.size()
                                + " requested tests matched any module classpath in " + manifestFile
                                + " (indexed " + classIndex.size() + " classes across " + classpaths.size()
                                + " modules). Verify that axiom-export produced non-empty classpaths.");
            }

            // The lane is applied only now: the check above is about the whole request, and a
            // lane that holds none of it is a job with nothing to do, not a broken manifest
            if (lane != Lane.ALL) {
                LaneSplit split = splitByLane(byModule, classIndex);
                boolean heavyLane = lane == Lane.HEAVY;
                Map<String, List<TestSpec>> mine = heavyLane ? split.heavy() : split.fast();
                if (mine.isEmpty()) {
                    if (heavyLane) {
                        System.err.printf(
                                "[axiom-runner] lane heavy: none of the %d requested tests is in a heavy class; nothing to run%n",
                                testIds.size());
                    } else {
                        System.err.printf(
                                "[axiom-runner] lane fast: all of the %d requested tests are in heavy classes (%s), which"
                                        + " --lane heavy runs; nothing to run%n",
                                testIds.size(), sampleOf(split.heavyClasses(), 10));
                    }
                    long ms = (System.nanoTime() - tStart) / 1_000_000L;
                    rec.markUndispatched(Reconciliation.OTHER_LANE, "the " + (heavyLane ? "fast" : "heavy") + " lane runs it");
                    return new RunSummary(testIds.size(), 0, 0, 0L, 0L, ms, List.of()).withReconciliation(rec.report());
                }
                if (heavyLane) {
                    System.err.printf(
                            "[axiom-runner] lane heavy: running %d test(s) of %d heavy class(es) (ArchUnit): %s;"
                                    + " the fast lane holds the other %d test(s)%n",
                            split.heavyTests(), split.heavyClasses().size(), sampleOf(split.heavyClasses(), 10),
                            split.fastTests());
                } else {
                    System.err.printf(
                            "[axiom-runner] lane fast: running %d test(s); the heavy lane holds the other %d test(s)"
                                    + " in %d heavy class(es)%s%n",
                            split.fastTests(), split.heavyTests(), split.heavyClasses().size(),
                            split.heavyClasses().isEmpty() ? "" : ": " + sampleOf(split.heavyClasses(), 10));
                }
                byModule = new TreeMap<>(mine);
            }
            byModule.forEach((row, specs) -> {
                for (TestSpec spec : specs) rec.dispatched(spec.id(), row);
            });
            rec.markUndispatched(Reconciliation.OTHER_LANE,
                    "the " + (lane == Lane.HEAVY ? "fast" : "heavy") + " lane runs it");

            int totalClasses = 0;
            boolean hasSysProps = false;
            boolean launchedLikeGradle = false;
            boolean hasEnvOverrides = false;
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
                if (mcp != null && mcp.launch().envOverridesHash() != null) {
                    hasEnvOverrides = true;
                }
            }

            boolean forceInProcess = Boolean.getBoolean("axiom.runner.inprocess");
            boolean forceForked = Boolean.getBoolean("axiom.runner.forked");
            boolean useForkedPool = hasEnvOverrides || launcher.options.needsForks()
                    || (!forceInProcess
                            && (forceForked || (launchedLikeGradle && !warm) || byModule.size() > 2 || totalClasses > 25
                                    || (hasSysProps && threads > 1)));

            RunSummary s;
            if (useForkedPool) {
                List<ModuleClasspath> rows = byModule.keySet().stream().map(classpaths::get).toList();
                launcher.prepare(rows);
                s = new ForkedRun(classpaths, classIndex, threads, executor, launcher, rec, xml)
                        .run(byModule, testIds.size(), tStart);
                launcher.afterRun(rows, s.failed() == 0);
            } else {
                s = executeInProcess(byModule, testIds.size(), tStart, rec);
            }
            return s.withReconciliation(rec.report());
        }

        private RunSummary executeInProcess(
                Map<String, List<TestSpec>> byModule, int totalRequested, long tStart, Reconciliation rec) throws Exception {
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
            AtomicInteger skippedCount = new AtomicInteger();
            List<String> failures = Collections.synchronizedList(new ArrayList<>());
            List<String> notes = Collections.synchronizedList(new ArrayList<>());
            java.util.concurrent.atomic.AtomicLong firstFailureNanos = new java.util.concurrent.atomic.AtomicLong(-1L);
            ClassLoader parent = ClassLoader.getPlatformClassLoader();
            ThreadLocal<LinkedHashMap<String, URLClassLoader>> localLoaders = this.workerLoaders;

            List<Callable<Void>> tasks = new ArrayList<>(batches.size());
            for (ClassBatch batch : batches) {
                ModuleClasspath mcp = classpaths.get(batch.moduleId());
                if (mcp == null) {
                    // Never a silent skip: a test that was handed to a task and did not run fails
                    String why = "the manifest has no classpath for " + batch.moduleId();
                    failedCount.addAndGet(batch.specs().size());
                    failures.add(batch.moduleId() + " -> " + batch.specs().size() + " tests of " + batch.className()
                            + " did not run: " + why);
                    for (TestSpec spec : batch.specs()) rec.reported(spec.id(), TestExecution.FAILED, 0, why);
                    continue;
                }
                tasks.add(() -> {
                    URLClassLoader cl = localLoaders.get().computeIfAbsent(batch.moduleId(), k -> {
                        URLClassLoader created = new URLClassLoader(mcp.urls().toArray(new URL[0]), parent);
                        allLoaders.add(created);
                        return created;
                    });
                    TestExecution.ClassResult r = executeClassBatchInProcess(cl, mcp, batch.className(), batch.specs());
                    passedCount.addAndGet(r.passed());
                    failedCount.addAndGet(r.failed());
                    skippedCount.addAndGet(r.skipped());
                    failures.addAll(r.failures());
                    notes.addAll(r.notes());
                    for (int i = 0; i < batch.specs().size(); i++) {
                        TestExecution.Outcome o = i < r.outcomes().size() ? r.outcomes().get(i) : null;
                        if (o != null) rec.reported(batch.specs().get(i).id(), o.kind(), o.invocations(), null);
                    }
                    if (r.failed() > 0) firstFailureNanos.compareAndSet(-1L, System.nanoTime());
                    return null;
                });
            }

            List<Future<Void>> futures = executor.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }

            long execMs = (System.nanoTime() - tStart) / 1_000_000L;
            long firstFailure = firstFailureNanos.get();
            return new RunSummary(
                    totalRequested, passedCount.get(), failedCount.get(), 0L, execMs, execMs, failures, notes,
                    RunTimeline.Snapshot.inProcess(firstFailure < 0L ? -1L : (firstFailure - tStart) / 1_000_000L, execMs),
                    skippedCount.get(), null);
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
            requested.add(s.requested());
        }
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            Map<String, String> filterProps = taskFilterSystemProperties(mcp.launch());
            boolean needsSysPropLock = !mcp.systemProperties().isEmpty() || !filterProps.isEmpty();
            if (!needsSysPropLock) {
                try {
                    needsSysPropLock = TestExecution.isRobolectricClass(cl.loadClass(className));
                } catch (Throwable ignored) {
                    // runClass reports a class that cannot be loaded
                }
            }
            if (needsSysPropLock) {
                synchronized (SYSPROP_LOCK) {
                    Map<String, String> combined = new LinkedHashMap<>(mcp.systemProperties());
                    combined.putAll(filterProps);
                    Map<String, String> previous = applySystemProperties(combined);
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

    /** Encodes JUnit Platform tag/engine filters from {@link Launch} as worker system properties. */
    static Map<String, String> taskFilterSystemProperties(Launch launch) {
        if (launch == null) return Map.of();
        Map<String, String> props = new LinkedHashMap<>();
        if (!launch.includeTags().isEmpty()) {
            props.put(TestExecution.PROP_INCLUDE_TAGS, encodeListProp(launch.includeTags()));
        }
        if (!launch.excludeTags().isEmpty()) {
            props.put(TestExecution.PROP_EXCLUDE_TAGS, encodeListProp(launch.excludeTags()));
        }
        if (!launch.includeEngines().isEmpty()) {
            props.put(TestExecution.PROP_INCLUDE_ENGINES, encodeListProp(launch.includeEngines()));
        }
        if (!launch.excludeEngines().isEmpty()) {
            props.put(TestExecution.PROP_EXCLUDE_ENGINES, encodeListProp(launch.excludeEngines()));
        }
        return props;
    }

    private static String encodeListProp(List<String> values) {
        return Base64.getEncoder().encodeToString(String.join("\n", values).getBytes(StandardCharsets.UTF_8));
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
