package dev.axiom.runner;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the requested tests of one loaded test class with the framework the class uses.
 *
 * <p>This is the part of the runner that lives inside a worker JVM. A worker is started with
 * the module's own test classpath plus a directory that holds only this class,
 * {@link AxiomWorkerMain} and {@code dev.axiom.runner.junit4}, so nothing here may refer to
 * any other Axiom class: only to the JDK, and reflectively to the test frameworks.
 */
public final class TestExecution {

    private static final Pattern UNIQUE_ID_CLASS = Pattern.compile("\\[(?:runner|class):([^\\]]+)\\]");
    private static final String JUNIT4_HELPER_PACKAGE = "dev.axiom.runner.junit4.";
    /** Last (class loader, helper method) pair used by this thread. */
    private static final ThreadLocal<Object[]> JUNIT4_HELPER = new ThreadLocal<>();

    private TestExecution() {}

    private static final Pattern CLASS_NAME = Pattern.compile("[\\p{L}_$][\\w$\\p{L}]*(?:\\.[\\p{L}_$][\\w$\\p{L}]*)*");

    /** The start of {@link Requested#request} that names the class to run. */
    private static final Pattern INHERITED = Pattern.compile("(" + CLASS_NAME.pattern() + ")>(?!$)");

    /**
     * One requested test: {@code fqcn#method}, a JUnit Platform unique id with its class, or the name of a
     * TestNG class, a Spock spec or a Kotest spec, whose tests are selected together.
     *
     * @param className the test class to run
     * @param nestedClass for a test of a {@code @Nested} class that {@code className} inherits from a superclass
     *     ({@link NestedClasses}): that nested class, which declares {@code methodName}; otherwise null
     */
    public record Requested(String className, String methodName, String uniqueId, String nestedClass) {
        public Requested(String className, String methodName, String uniqueId) {
            this(className, methodName, uniqueId, null);
        }

        /** The id under which the test is recorded. It does not name the class that inherits a nested one. */
        public String id() {
            String cls = nestedClass != null ? nestedClass : className;
            return uniqueId != null ? uniqueId : methodName.isEmpty() ? cls : cls + "#" + methodName;
        }

        /** What a worker is sent: the id, after the class to run if the id does not name that. */
        String request() {
            return nestedClass == null ? id() : className + ">" + id();
        }

        static Requested parseRequest(String line) {
            Matcher m = INHERITED.matcher(line);
            if (!m.lookingAt()) return parse(line);
            Requested test = parse(line.substring(m.end()));
            return test == null ? null : new Requested(m.group(1), test.methodName(), null, test.className());
        }

        boolean isWholeClass() {
            return uniqueId == null && methodName.isEmpty();
        }
    }

    /** System properties carrying a Gradle Test task's JUnit Platform tag/engine filters to workers. */
    static final String PROP_INCLUDE_TAGS = "axiom.run.includeTags";
    static final String PROP_EXCLUDE_TAGS = "axiom.run.excludeTags";
    static final String PROP_INCLUDE_ENGINES = "axiom.run.includeEngines";
    static final String PROP_EXCLUDE_ENGINES = "axiom.run.excludeEngines";

    /** The requested test ran and passed. */
    public static final String PASSED = "passed";
    /** The requested test failed, or something it depends on (its class, a fixture, the engine) did. */
    public static final String FAILED = "failed";
    /** The requested test was not run on purpose: {@code @Ignore}, {@code @Disabled} or an execution condition. */
    public static final String SKIPPED = "skipped";
    /** The requested test started and stopped on a failed assumption. */
    public static final String ABORTED = "aborted";
    /**
     * The requested name is not in its class any more (or names nothing the engine finds), so
     * the rest of the class ran in its place and nothing failed.
     */
    public static final String CLASS = "class";

    private static final boolean TIMED = Boolean.getBoolean("axiom.worker.xml");

    /**
     * What happened to one requested test.
     *
     * @param kind {@link #PASSED}, {@link #FAILED}, {@link #SKIPPED}, {@link #ABORTED} or {@link #CLASS}
     * @param invocations how many test executions the request stood for: more than one for the
     *     invocations of a parameterized test or the tests of a {@code @TestFactory}, the tests
     *     of the class for {@link #CLASS}, none for a skipped test
     * @param nanos elapsed method time for XML, or -1 when unavailable
     * @param failures for XML, the lines of {@link ClassResult#failures} that belong to this test; empty when unknown
     */
    public record Outcome(String kind, int invocations, long nanos, List<String> failures) {
        public Outcome(String kind, int invocations, long nanos) {
            this(kind, invocations, nanos, List.of());
        }

        public Outcome(String kind, int invocations) {
            this(kind, invocations, -1);
        }

        /** {@code kind \t invocations}, as a worker sends it. */
        public String encode() {
            return kind + "\t" + invocations;
        }
    }

    /**
     * What running the requested tests of one class gave.
     *
     * <p>{@code passed}, {@code failed} and {@code skipped} count requested tests, one each, so
     * that they add up to the number requested: a parameterized test is one test however many
     * invocations it has. {@code failed} can be larger by failures that belong to no requested
     * test (an engine that fails on its own), which must still fail the run.
     *
     * @param failures one {@code id -> reason} line per failure
     * @param notes things that are not failures but must not go unseen, for example a requested
     *     name that no longer exists and was covered by running the whole class
     * @param outcomes one per requested test, in the order they were requested
     */
    public record ClassResult(
            int passed, int failed, int skipped, List<String> failures, List<String> notes, List<Outcome> outcomes) {
        public ClassResult(int passed, int failed, List<String> failures, List<String> notes) {
            this(passed, failed, 0, failures, notes, List.of());
        }
    }

    /** Parses {@code fqcn#method}, a JUnit Platform unique id ({@code [engine:...]}) or a class name; null if none of them. */
    public static Requested parse(String rawId) {
        if (rawId == null || rawId.isBlank()) return null;
        if (rawId.startsWith("[engine:")) {
            Matcher m = UNIQUE_ID_CLASS.matcher(rawId);
            if (!m.find()) return null;
            return new Requested(m.group(1), "", rawId);
        }
        int hash = rawId.indexOf('#');
        if (hash < 0) return CLASS_NAME.matcher(rawId).matches() ? new Requested(rawId, "", null) : null;
        if (hash <= 0 || hash >= rawId.length() - 1) return null;
        return new Requested(rawId.substring(0, hash), rawId.substring(hash + 1), null);
    }

    /**
     * Dispatches one test class to the engine that runs it:
     * <ol>
     *   <li>the JUnit Platform launcher for {@code [engine:...]} unique ids, ArchUnit
     *       ({@code @AnalyzeClasses} / {@code @ArchTest} fields) and Jupiter classes;</li>
     *   <li>JUnit 4 for {@code @org.junit.Test} and {@code @RunWith(...)} classes, Robolectric
     *       included;</li>
     *   <li>plain reflection for Jupiter classes when the launcher is not on the classpath.</li>
     * </ol>
     * Never throws: a class that cannot be loaded or run fails all of its requested tests.
     */
    public static ClassResult runClass(ClassLoader cl, String className, List<Requested> specs) {
        Tally tally = new Tally(specs.size());
        try {
            Class<?> testClass = cl.loadClass(className);
            boolean hasUniqueIds = specs.stream().anyMatch(s -> s.uniqueId() != null);
            boolean isArchUnit = isArchUnitClass(testClass, specs);
            boolean isWholeClass = specs.stream().anyMatch(Requested::isWholeClass);
            // A class with @RunWith is a JUnit 4 class whatever its members look like: an ArchUnit
            // class of archunit-junit4 has only @ArchTest fields, a JUnit 3 class only testX methods
            boolean runWith = hasRunWith(testClass);
            boolean hasJunit4 = hasClass(cl, "org.junit.runner.JUnitCore")
                    && (hasJunit4Tests(testClass) || runWith || isJunit3Class(testClass));
            boolean hasJunitPlatform = hasClass(cl, "org.junit.platform.launcher.core.LauncherFactory");
            if (!hasJunitPlatform && specs.stream().anyMatch(s -> s.nestedClass() != null)) {
                throw new IllegalStateException("only the JUnit Platform can run an inherited @Nested class, and its launcher"
                        + " (junit-platform-launcher) is not on the test runtime classpath");
            }

            // A class with JUnit 4 tests (even with @RunWith) may have Jupiter tests too (a class
            // half migrated, or one that extends a JUnit 4 base class): those run on the JUnit
            // Platform, as Gradle runs them. Pure JUnit 4 / @RunWith classes return null here.
            int[] engines = hasJunitPlatform && hasJunit4 && !hasUniqueIds && !isArchUnit && !isWholeClass
                    ? engines(testClass, specs) : null;
            if (engines != null) {
                splitBetweenEngines(cl, testClass, specs, engines, tally);
            } else if (isWholeClass && runWith && hasJunit4 && specs.size() == 1
                    && !Platform.isVintageExcluded() && !Platform.hasTaskTagOrEngineFilters()) {
                viaJUnit4(cl, testClass, specs, tally);
            } else if (hasJunitPlatform && (isWholeClass || hasUniqueIds || (isArchUnit && !runWith) || !hasJunit4)) {
                viaJUnitPlatform(cl, testClass, specs, isArchUnit, tally);
            } else if (isWholeClass) {
                throw new IllegalStateException("only the JUnit Platform can run a whole class, and its launcher"
                        + " (junit-platform-launcher) is not on the test runtime classpath");
            } else if (hasJunit4) {
                if (Platform.isVintageExcluded()) {
                    for (int i = 0; i < specs.size(); i++) tally.outcomes[i] = new Outcome(SKIPPED, 0);
                } else if (hasJunitPlatform && Platform.hasTaskTagOrEngineFilters()
                        && hasClass(cl, "org.junit.vintage.engine.VintageTestEngine")) {
                    viaJUnitPlatform(cl, testClass, specs, isArchUnit, tally);
                } else {
                    viaJUnit4(cl, testClass, specs, tally);
                }
            } else {
                jupiterDirect(testClass, specs, tally);
            }
        } catch (Throwable t) {
            // Whatever was counted before the engine gave up is not trustworthy
            tally = new Tally(specs.size());
            for (int i = 0; i < specs.size(); i++) tally.outcomes[i] = new Outcome(FAILED, 0);
            // A reflective call wraps what the engine threw; the wrapper says nothing
            Throwable cause = t;
            while (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            Throwable root = cause;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            tally.failures.add(className + " -> " + cause + (root == cause ? "" : " (caused by " + root + ")"));
        }
        return tally.result(className, specs);
    }

    private static final int ON_JUNIT4 = 1;
    private static final int ON_PLATFORM = 2;
    /** On the JUnit Platform only for what may stand in there: a Platform that finds nothing in the class proves nothing. */
    private static final int STAND_IN = 4;
    /** The name is a method of the class, though no test by its own annotations. */
    private static final int A_METHOD = 8;

    /**
     * For a class that has JUnit 4 tests and Jupiter tests too, the engines each request runs
     * on; null for a class without Jupiter tests. A Jupiter test runs on the JUnit Platform and
     * a JUnit 4 test on JUnit 4. A name that both have (an overload), a name that is gone and a
     * method that is no test any more run on both, so whatever stands in for them in either
     * half of the class counts.
     */
    private static int[] engines(Class<?> testClass, List<Requested> specs) {
        if (!hasJupiterTests(testClass) && specs.stream().noneMatch(s -> s.nestedClass() != null)) return null;
        boolean junit3 = isJunit3Class(testClass);
        int[] out = new int[specs.size()];
        for (int i = 0; i < out.length; i++) {
            if (specs.get(i).nestedClass() != null) {
                out[i] = ON_PLATFORM;
                continue;
            }
            List<Method> named = methodsNamed(testClass, specs.get(i).methodName());
            if (named.isEmpty()) named = methodsNamed(testClass, bareName(specs.get(i).methodName()));
            int on = 0;
            for (Method m : named) {
                if (isTestable(m.getAnnotations(), new HashSet<>())) on |= ON_PLATFORM;
                if (isJunit4Test(testClass, m) || (junit3 && m.getName().startsWith("test"))) on |= ON_JUNIT4;
            }
            out[i] = on != 0 ? on : ON_JUNIT4 | ON_PLATFORM | STAND_IN | (named.isEmpty() ? 0 : A_METHOD);
        }
        return out;
    }

    /** Whether the class (or a class or interface above it) declares a Jupiter test method. */
    private static boolean hasJupiterTests(Class<?> testClass) {
        List<Class<?>> types = new ArrayList<>();
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            types.add(c);
            types.addAll(Arrays.asList(c.getInterfaces()));
        }
        for (int i = 0; i < types.size(); i++) {
            Class<?> c = types.get(i);
            if (i >= 1 && c.isInterface()) types.addAll(Arrays.asList(c.getInterfaces()));
            for (Method m : c.getDeclaredMethods()) {
                if (isTestable(m.getAnnotations(), new HashSet<>())) return true;
            }
        }
        return false;
    }

    /** Annotated {@code @Testable}, directly or through an annotation ({@code @Test}, {@code @ParameterizedTest}, ...). */
    private static boolean isTestable(java.lang.annotation.Annotation[] annotations, Set<String> seen) {
        for (var ann : annotations) {
            Class<?> type = ann.annotationType();
            String name = type.getName();
            if ("org.junit.platform.commons.annotation.Testable".equals(name)) return true;
            if (name.startsWith("java.lang.") || !seen.add(name)) continue;
            if (isTestable(type.getAnnotations(), seen)) return true;
        }
        return false;
    }

    /**
     * Runs the Jupiter requests of a class on the JUnit Platform (without the vintage engine,
     * which would report the Jupiter methods as JUnit 4 tests it cannot find) and the JUnit 4
     * requests on JUnit 4. A request that runs on both comes to the worse of the two.
     */
    private static void splitBetweenEngines(
            ClassLoader cl, Class<?> testClass, List<Requested> specs, int[] engines, Tally tally) throws Exception {
        for (int engine : new int[] {ON_PLATFORM, ON_JUNIT4}) {
            List<Integer> index = new ArrayList<>();
            List<Requested> part = new ArrayList<>();
            for (int i = 0; i < specs.size(); i++) {
                if ((engines[i] & engine) != 0) {
                    index.add(i);
                    part.add(specs.get(i));
                }
            }
            if (part.isEmpty()) continue;
            Tally sub = new Tally(part.size());
            if (engine == ON_PLATFORM) {
                Platform p = platform(cl);
                p.withoutVintage = true;
                try {
                    viaJUnitPlatform(cl, testClass, part, false, sub);
                } finally {
                    p.withoutVintage = false;
                }
            } else if (Platform.isVintageExcluded()) {
                for (int k = 0; k < part.size(); k++) sub.outcomes[k] = new Outcome(SKIPPED, 0);
            } else if (Platform.hasTaskTagOrEngineFilters()
                    && hasClass(cl, "org.junit.vintage.engine.VintageTestEngine")) {
                Platform p = platform(cl);
                p.onlyVintage = true;
                try {
                    viaJUnitPlatform(cl, testClass, part, false, sub);
                } finally {
                    p.onlyVintage = false;
                }
            } else {
                viaJUnit4(cl, testClass, part, sub);
            }
            // A Platform that found nothing in the class (Jupiter skips the method, or only the
            // vintage engine is there) says nothing about names that are gone or no test
            boolean nothingFound = engine == ON_PLATFORM && sub.discoveredNothing;
            boolean anyJupiterRequest = false;
            for (int i : index) anyJupiterRequest |= (engines[i] & STAND_IN) == 0;
            if (nothingFound && !anyJupiterRequest) continue;
            for (int k = 0; k < part.size(); k++) {
                int i = index.get(k);
                if (nothingFound && (engines[i] & STAND_IN) != 0) continue;
                boolean both = (engines[i] & (ON_JUNIT4 | ON_PLATFORM)) == (ON_JUNIT4 | ON_PLATFORM);
                // A request that one engine gave no outcome fails (fail closed), even if the other ran it
                Outcome got = sub.outcomes[k] != null ? sub.outcomes[k] : new Outcome(FAILED, 0);
                if (both && tally.outcomes[i] != null && engine == ON_JUNIT4 && (engines[i] & A_METHOD) != 0
                        && !CLASS.equals(got.kind())) {
                    // JUnit 4 ran the name itself (an override of an inherited @Test without an
                    // annotation of its own): what it came to is the outcome, not the Jupiter stand-ins
                    tally.outcomes[i] = got;
                } else {
                    tally.outcomes[i] = both && tally.outcomes[i] != null ? worse(tally.outcomes[i], got) : got;
                }
            }
            tally.failures.addAll(sub.failures);
            tally.notes.addAll(sub.notes);
            tally.unattributedFailures += sub.unattributedFailures;
        }
    }

    /**
     * What a request that ran on two engines comes to: failed if either failed; otherwise the
     * stronger evidence that it ran (passed, then covered by its class, aborted, skipped).
     */
    static Outcome worse(Outcome a, Outcome b) {
        long nanos = a.nanos() < 0 || b.nanos() < 0 ? -1 : a.nanos() + b.nanos();
        int invocations = a.invocations() + b.invocations();
        List<String> failures = new ArrayList<>(a.failures());
        failures.addAll(b.failures());
        for (String kind : new String[] {FAILED, PASSED, CLASS, ABORTED, SKIPPED}) {
            if (kind.equals(a.kind()) || kind.equals(b.kind())) return new Outcome(kind, invocations, nanos, failures);
        }
        return new Outcome(a.kind(), invocations, nanos, failures);
    }

    private static final class Tally {
        /** Failures that belong to no requested test; they still count. */
        int unattributedFailures;
        /** The JUnit Platform discovered no test at all for the request. */
        boolean discoveredNothing;
        final Outcome[] outcomes;
        final List<String> failures = new ArrayList<>();
        final List<String> notes = new ArrayList<>();

        Tally(int requested) {
            this.outcomes = new Outcome[requested];
        }

        /**
         * Counts the outcomes. A requested test that got none was not accounted for by the
         * engine, so it fails: a test that should have run and cannot be shown to have run
         * must not pass.
         */
        ClassResult result(String className, List<Requested> specs) {
            int passed = 0;
            int failed = unattributedFailures;
            int skipped = 0;
            List<String> missing = new ArrayList<>();
            for (int i = 0; i < outcomes.length; i++) {
                if (outcomes[i] == null) {
                    outcomes[i] = new Outcome(FAILED, 0);
                    missing.add(specs.get(i).id());
                }
                switch (outcomes[i].kind()) {
                    case PASSED, CLASS -> passed++;
                    case SKIPPED, ABORTED -> skipped++;
                    default -> failed++;
                }
            }
            if (!missing.isEmpty()) {
                failures.add(className + " -> " + missing.size() + " requested test(s) have no result from the test"
                        + " engine, e.g. " + missing.subList(0, Math.min(3, missing.size())));
            }
            return new ClassResult(passed, failed, skipped, failures, notes, Arrays.asList(outcomes));
        }
    }

    /**
     * Runs the requested tests of one JUnit 4 class in a single pass (one runner, one filter,
     * one run) through {@code dev.axiom.runner.junit4.Junit4ClassRun}. Tests are matched by
     * {@code Description.getMethodName()}, the value the witness recorder writes, so names with
     * spaces, commas or parameter text match exactly.
     */
    private static void viaJUnit4(ClassLoader cl, Class<?> testClass, List<Requested> specs, Tally tally)
            throws Exception {
        String[] names = new String[specs.size()];
        for (int i = 0; i < names.length; i++) names[i] = specs.get(i).methodName();
        String[][] out;
        try {
            out = (String[][]) junit4ClassRun(cl).invoke(null, testClass, names);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
        String[] results = out[0];
        // The helper's third array says what each request came to; one without it (it cannot
        // happen with this helper) is read from the failures alone
        String[] kinds = out.length > 2 ? out[2] : new String[0];
        for (int i = 0; i < results.length; i++) {
            if (results[i] != null) {
                Outcome o = decodeOutcome(kinds, i);
                tally.outcomes[i] = new Outcome(FAILED, Math.max(1, o.invocations()), o.nanos());
                tally.failures.add(specs.get(i).id() + " -> " + results[i]);
            } else {
                Outcome o = decodeOutcome(kinds, i);
                // Without a failure the request did not fail, whatever the helper says
                tally.outcomes[i] = FAILED.equals(o.kind()) ? new Outcome(PASSED, o.invocations()) : o;
            }
        }
        tally.notes.addAll(Arrays.asList(out[1]));
    }

    /** Entry {@code i} of the JUnit 4 helper's outcomes ({@code kind \t invocations}); passed once if absent. */
    private static Outcome decodeOutcome(String[] kinds, int i) {
        if (i >= kinds.length || kinds[i] == null) return new Outcome(PASSED, 1);
        int tab = kinds[i].indexOf('\t');
        if (tab < 0) return new Outcome(kinds[i], 1);
        int n;
        long nanos = -1;
        try {
            int end = kinds[i].indexOf('\t', tab + 1);
            n = Integer.parseInt(kinds[i].substring(tab + 1, end < 0 ? kinds[i].length() : end));
            if (end >= 0) nanos = Long.parseLong(kinds[i].substring(end + 1));
        } catch (NumberFormatException e) {
            n = 1;
        }
        return new Outcome(kinds[i].substring(0, tab), n, nanos);
    }

    /**
     * The JUnit 4 helper links against JUnit 4, which only exists on the module's classpath.
     * In a worker JVM that classpath is the application class path and the helper loads from
     * it directly. In-process, where the module has its own class loader, the helper is defined
     * from its bytes in a child of that loader.
     */
    private static Method junit4ClassRun(ClassLoader moduleLoader) throws Exception {
        Object[] cached = JUNIT4_HELPER.get();
        if (cached != null && cached[0] == moduleLoader) {
            return (Method) cached[1];
        }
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
                        try (var in = TestExecution.class.getResourceAsStream(resource)) {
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
                .getMethod("runDetailed", Class.class, String[].class);
        JUNIT4_HELPER.set(new Object[] {moduleLoader, run});
        return run;
    }

    /**
     * Drops this thread's JUnit 4 helper and JUnit Platform handles if they belong to
     * {@code moduleLoader}. The helper's class loader is a child of the module's, and the
     * handles are its classes, so while a thread holds them the module's loader and every class
     * it defined cannot be collected.
     */
    static void forget(ClassLoader moduleLoader) {
        Object[] cached = JUNIT4_HELPER.get();
        if (cached != null && cached[0] == moduleLoader) {
            JUNIT4_HELPER.remove();
        }
        Platform platform = PLATFORM.get();
        if (platform != null && platform.cl == moduleLoader) {
            PLATFORM.remove();
        }
    }

    /**
     * Runs Jupiter, ArchUnit ({@code @ArchTest} fields) and {@code [engine:...]} unique ids through
     * the JUnit Platform launcher, and works out what each requested test came to.
     *
     * <p>The request is discovered first. A requested test that the discovered plan has nothing
     * for is treated like a name that is not in the class any more: a method that exists but is
     * no test (its {@code @Test} was removed), a unique id that names nothing now, a method the
     * engine does not take. The whole class then runs in its place, so nothing that was asked
     * for is dropped without a word.
     *
     * <p>Each requested test is matched to the tests of the run by unique id (and everything
     * under it) or by its method; it fails if one of them fails or if a container above it does
     * ({@code @BeforeAll}, {@code @AfterAll}, class initialization), and it is skipped or aborted
     * if that is all that happened to it.
     */
    private static void viaJUnitPlatform(
            ClassLoader cl, Class<?> testClass, List<Requested> specs, boolean isArchUnit, Tally tally)
            throws Exception {
        Platform p = platform(cl);
        Object session = p.openSession();
        try {
            runOnPlatform(p, p.launcher(session), testClass, specs, isArchUnit, tally);
        } finally {
            Platform.close(session);
        }
    }

    private static void runOnPlatform(
            Platform p, Object launcher, Class<?> testClass, List<Requested> specs, boolean isArchUnit, Tally tally)
            throws Exception {
        int n = specs.size();
        // Requested names that are no method of the class any more (renamed or removed since
        // the ids were recorded): the whole class runs instead, which covers whatever replaced them
        boolean[] gone = new boolean[n];
        Set<String> uniqueIds = new java.util.LinkedHashSet<>();
        Set<Method> methods = new java.util.LinkedHashSet<>();
        List<Object> nestedMethods = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Requested spec = specs.get(i);
            if (spec.uniqueId() != null) {
                uniqueIds.add(staticUniqueId(spec.uniqueId()));
                continue;
            }
            if (isArchUnit || spec.isWholeClass()) continue;
            // Recorded ids carry the method name only (MethodSource.getMethodName()), so select
            // the reflected Method: a by-name selector only finds methods without parameters.
            List<List<Class<?>>> ways = spec.nestedClass() == null ? List.of() : waysTo(testClass, spec.nestedClass());
            Class<?> declaring = spec.nestedClass() == null ? testClass : ways.isEmpty() ? null : last(ways.get(0));
            List<Method> named = declaring == null ? List.of() : methodsNamed(declaring, spec.methodName());
            if (named.isEmpty() && declaring != null) named = methodsNamed(declaring, bareName(spec.methodName()));
            if (named.isEmpty()) gone[i] = true;
            else if (spec.nestedClass() == null) methods.addAll(named);
            else for (List<Class<?>> way : ways) for (Method m : named) nestedMethods.add(p.nestedMethod(way, m));
        }
        // ArchUnit @ArchTest fields are discovered at the class level by ArchUnitTestEngine
        boolean wholeClass = isArchUnit || anyOf(gone) || specs.stream().anyMatch(Requested::isWholeClass);
        List<Object> baseSelectors = wholeClass ? p.classAnd(testClass, uniqueIds) : p.selectors(testClass, uniqueIds, methods);
        // A class that runs whole runs its nested classes too
        if (!wholeClass) baseSelectors.addAll(nestedMethods);

        Object request = p.request(baseSelectors);
        Object plan;
        try {
            plan = p.discover(launcher, request);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // Jupiter 5.11 fails the whole discovery on a unique id whose method is gone. Find
            // the ids that resolve no more, one at a time, and run the class in their place.
            Set<String> unresolved = p.unresolvable(launcher, uniqueIds);
            if (unresolved.isEmpty()) throw e;
            for (int i = 0; i < n; i++) {
                Requested spec = specs.get(i);
                if (spec.uniqueId() != null && unresolved.contains(staticUniqueId(spec.uniqueId()))) gone[i] = true;
            }
            uniqueIds.removeAll(unresolved);
            wholeClass = true;
            baseSelectors = p.classAnd(testClass, uniqueIds);
            request = p.request(baseSelectors);
            plan = p.discover(launcher, request);
        }
        boolean[] filteredByTask = new boolean[n];
        Index planIndex = null;
        if (!isArchUnit) {
            Index discovered = p.index(plan);
            planIndex = discovered;
            List<String> stale = new ArrayList<>();
            boolean undiscovered = false;
            Index unfiltered = null;
            for (int i = 0; i < n; i++) {
                if (gone[i] || !discovered.match(specs.get(i), testClass, false).isEmpty()) continue;
                if (p.hasTaskDiscoveryFilters()) {
                    if (unfiltered == null) {
                        unfiltered = p.index(p.discover(launcher, p.request(baseSelectors, false)));
                    }
                    if (!unfiltered.match(specs.get(i), testClass, false).isEmpty()) {
                        // Excluded by the Gradle task's JUnit Platform tag/engine filters: skip cleanly
                        filteredByTask[i] = true;
                        tally.outcomes[i] = new Outcome(SKIPPED, 0);
                        continue;
                    }
                }
                gone[i] = true;
                undiscovered = true;
                if (specs.get(i).uniqueId() != null) stale.add(staticUniqueId(specs.get(i).uniqueId()));
            }
            // A class that already runs whole needs no second discovery unless a stale id leaves its selectors
            if (undiscovered && (!wholeClass || !stale.isEmpty())) {
                // A unique id that names nothing any more is dropped by the engines without a
                // word (or, by the vintage engine, turned into a failing initializationError),
                // and so is a method that is no test: run the class for them
                Set<String> live = new java.util.LinkedHashSet<>(uniqueIds);
                live.removeAll(stale);
                request = p.request(p.classAnd(testClass, live));
                plan = p.discover(launcher, request);
                planIndex = p.index(plan);
            }
        }
        if (planIndex == null) planIndex = p.index(plan);

        // The recorder starts from the plan that runs, so it only reads what each event adds
        Platform.Recorder recorder = p.recorder(planIndex, testClass.getName());
        Object summaryListener = p.summaryListener();
        p.execute(launcher, plan, request, recorder, summaryListener);
        Index ran = recorder.snapshot();

        long found = p.testsFound(summaryListener);
        long containersFailed = p.containersFailed(summaryListener);
        tally.failures.addAll(p.failures(summaryListener, testClass.getName()));

        // What each request came to. A name that reflection did not find may still be a test
        // the engine has (a default method of an interface): it gets its own outcome. The
        // tests no request claims stand in for the names that are really gone.
        Set<String> claimed = new HashSet<>();
        for (int i = 0; i < n; i++) {
            if (filteredByTask[i]) continue;
            Set<String> matched = ran.match(specs.get(i), testClass, isArchUnit);
            if (matched.isEmpty()) {
                // A name that is gone, or a rule of an ArchUnit class, which ran as a whole
                gone[i] = true;
                continue;
            }
            gone[i] = false;
            Set<String> covered = ran.withDescendants(matched);
            claimed.addAll(covered);
            tally.outcomes[i] = ran.outcome(covered, matched);
        }
        if (anyOf(gone)) {
            Outcome standIn = ran.standInOutcome(claimed);
            List<String> goneNames = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (!gone[i]) continue;
                tally.outcomes[i] = standIn;
                if (!isArchUnit) goneNames.add(specs.get(i).uniqueId() != null || specs.get(i).isWholeClass()
                                || specs.get(i).nestedClass() != null
                        ? specs.get(i).id() : specs.get(i).methodName());
            }
            if (!goneNames.isEmpty() && standIn != null && CLASS.equals(standIn.kind())) {
                tally.notes.add(goneNote(testClass.getName(), goneNames, (int) found));
            }
        } else {
            // A failure that no requested test accounts for (an engine that failed on its own) still fails the class
            tally.unattributedFailures += ran.failuresOutside(claimed);
        }
        if (found == 0L && containersFailed == 0L && Arrays.stream(tally.outcomes).allMatch(o -> o == null)) {
            // Fail closed: nothing at all was discovered for what was requested (a skipped
            // container or an empty @TestFactory that was asked for has an outcome already)
            for (int i = 0; i < n; i++) tally.outcomes[i] = new Outcome(FAILED, 0);
            tally.discoveredNothing = true;
            tally.failures.add(testClass.getName() + " -> JUnit Platform discovered 0 tests for "
                    + n + " requested id(s), first: " + specs.get(0).id());
        }
    }

    private static Class<?> last(List<Class<?>> way) {
        return way.get(way.size() - 1);
    }

    /** Each way from {@code testClass} to the nested class, both included. See {@link NestedClasses}. */
    private static List<List<Class<?>>> waysTo(Class<?> testClass, String nestedClass) throws ClassNotFoundException {
        ClassLoader cl = testClass.getClassLoader();
        List<List<Class<?>>> out = new ArrayList<>();
        for (NestedClasses.Way way : NestedClasses.ways(testClass.getName(), name -> typeOf(cl, name))) {
            if (!way.last().equals(nestedClass)) continue;
            List<Class<?>> classes = new ArrayList<>();
            classes.add(testClass);
            for (String name : way.nested()) classes.add(Class.forName(name, false, cl));
            out.add(classes);
        }
        return out;
    }

    private static NestedClasses.Type typeOf(ClassLoader cl, String name) {
        Class<?> c;
        try {
            c = Class.forName(name, false, cl);
        } catch (ClassNotFoundException | LinkageError unreadable) {
            return null;
        }
        List<String> inner = new ArrayList<>();
        for (Class<?> member : c.getDeclaredClasses()) {
            if (!java.lang.reflect.Modifier.isStatic(member.getModifiers())) inner.add(member.getName());
        }
        boolean isInner = c.getEnclosingClass() != null
                && (!c.isMemberClass() || !java.lang.reflect.Modifier.isStatic(c.getModifiers()));
        return new NestedClasses.Type(
                c.getModifiers(), c.getSuperclass() == null ? null : c.getSuperclass().getName(), inner, isInner);
    }

    private static boolean anyOf(boolean[] flags) {
        for (boolean f : flags) {
            if (f) return true;
        }
        return false;
    }

    /**
     * {@code adds[1]} -> {@code adds}. Only a bracket is cut: a Kotlin test name may contain a
     * parenthesis ({@code `returns 0 (empty input)`}), and a prefix of it is another method.
     */
    static String bareName(String name) {
        int bracket = name.indexOf('[');
        return bracket > 0 ? name.substring(0, bracket) : name;
    }

    /** Last JUnit Platform handles used by this thread, for the class loader they were resolved in. */
    private static final ThreadLocal<Platform> PLATFORM = new ThreadLocal<>();

    /** The JUnit Platform handles of a module's class loader, resolved once per thread and loader. */
    private static Platform platform(ClassLoader cl) throws Exception {
        Platform cached = PLATFORM.get();
        if (cached != null && cached.cl == cl) return cached;
        Platform p = new Platform(cl);
        PLATFORM.set(p);
        return p;
    }

    /**
     * The JUnit Platform launcher, reached by reflection through PUBLIC types only. The objects
     * the launcher hands back (SessionPerRequestLauncher, MutableTestExecutionSummary, its
     * Failure) are package-private classes, so looking methods up on getClass() fails with
     * IllegalAccessException even though the methods themselves are public. Every handle is
     * looked up once: a class run costs no reflective lookups.
     */
    private static final class Platform {
        final ClassLoader cl;
        final Class<?> execListenerIface;
        final Class<?> selectorIface;
        final Method getUniqueId;
        final Method getParentId;
        final Method isTest;
        final Method getSource;
        final Method getDisplayName;
        final Class<?> methodSourceCls;
        final Method methodSourceClassName;
        final Method methodSourceMethodName;
        final Method resultStatus;
        final Method resultThrowable;
        final Method create;
        /** {@code LauncherFactory.openSession()} and {@code LauncherSession.getLauncher()}; null before JUnit Platform 1.8. */
        final Method openSession;
        final Method sessionLauncher;
        final Method selectMethod;
        final Method selectClass;
        final Method selectUniqueId;
        final Method newRequest;
        final Method requestSelectors;
        final Method buildRequest;
        final Method discover;
        /** {@code Launcher.execute(TestPlan, TestExecutionListener...)}; null if the launcher has none. */
        final Method executePlan;
        final Method executeRequest;
        final Class<?> summaryListenerCls;
        final Method getSummary;
        final Method testsFound;
        final Method containersFailed;
        final Method getFailures;
        final Method failureIdentifier;
        final Method failureException;
        final Method planRoots;
        final Method planDescendants;

        Platform(ClassLoader cl) throws Exception {
            this.cl = cl;
            Class<?> launcherIface = cl.loadClass("org.junit.platform.launcher.Launcher");
            Class<?> reqBuilderCls = cl.loadClass("org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder");
            Class<?> selectorsCls = cl.loadClass("org.junit.platform.engine.discovery.DiscoverySelectors");
            selectorIface = cl.loadClass("org.junit.platform.engine.DiscoverySelector");
            summaryListenerCls = cl.loadClass("org.junit.platform.launcher.listeners.SummaryGeneratingListener");
            Class<?> summaryIface = cl.loadClass("org.junit.platform.launcher.listeners.TestExecutionSummary");
            Class<?> failureIface = cl.loadClass("org.junit.platform.launcher.listeners.TestExecutionSummary$Failure");
            Class<?> testIdentifierCls = cl.loadClass("org.junit.platform.launcher.TestIdentifier");
            execListenerIface = cl.loadClass("org.junit.platform.launcher.TestExecutionListener");
            Class<?> discoveryReqIface = cl.loadClass("org.junit.platform.launcher.LauncherDiscoveryRequest");
            Class<?> testPlanCls = cl.loadClass("org.junit.platform.launcher.TestPlan");
            Class<?> factory = cl.loadClass("org.junit.platform.launcher.core.LauncherFactory");
            Class<?> listenerArray = java.lang.reflect.Array.newInstance(execListenerIface, 0).getClass();
            methodSourceCls = cl.loadClass("org.junit.platform.engine.support.descriptor.MethodSource");
            getUniqueId = testIdentifierCls.getMethod("getUniqueId");
            getParentId = testIdentifierCls.getMethod("getParentId");
            isTest = testIdentifierCls.getMethod("isTest");
            getSource = testIdentifierCls.getMethod("getSource");
            getDisplayName = testIdentifierCls.getMethod("getDisplayName");
            methodSourceClassName = methodSourceCls.getMethod("getClassName");
            methodSourceMethodName = methodSourceCls.getMethod("getMethodName");
            resultStatus = cl.loadClass("org.junit.platform.engine.TestExecutionResult").getMethod("getStatus");
            resultThrowable = cl.loadClass("org.junit.platform.engine.TestExecutionResult").getMethod("getThrowable");
            create = factory.getMethod("create");
            Method open = null;
            Method sessionGet = null;
            try {
                open = factory.getMethod("openSession");
                sessionGet = cl.loadClass("org.junit.platform.launcher.LauncherSession").getMethod("getLauncher");
            } catch (NoSuchMethodException | ClassNotFoundException older) {
                open = null;
            }
            openSession = open;
            sessionLauncher = sessionGet;
            selectMethod = selectorsCls.getMethod("selectMethod", Class.class, Method.class);
            selectClass = selectorsCls.getMethod("selectClass", Class.class);
            selectUniqueId = selectorsCls.getMethod("selectUniqueId", String.class);
            newRequest = reqBuilderCls.getMethod("request");
            requestSelectors = reqBuilderCls.getMethod("selectors",
                    java.lang.reflect.Array.newInstance(selectorIface, 0).getClass());
            buildRequest = reqBuilderCls.getMethod("build");
            discover = launcherIface.getMethod("discover", discoveryReqIface);
            Method byPlan;
            try {
                byPlan = launcherIface.getMethod("execute", testPlanCls, listenerArray);
            } catch (NoSuchMethodException older) {
                byPlan = null;
            }
            executePlan = byPlan;
            executeRequest = launcherIface.getMethod("execute", discoveryReqIface, listenerArray);
            getSummary = summaryListenerCls.getMethod("getSummary");
            testsFound = summaryIface.getMethod("getTestsFoundCount");
            containersFailed = summaryIface.getMethod("getContainersFailedCount");
            getFailures = summaryIface.getMethod("getFailures");
            failureIdentifier = failureIface.getMethod("getTestIdentifier");
            failureException = failureIface.getMethod("getException");
            planRoots = testPlanCls.getMethod("getRoots");
            planDescendants = testPlanCls.getMethod("getDescendants", testIdentifierCls);
        }

        /**
         * One launcher session for the discovery and the run of a class, or null before JUnit
         * Platform 1.8. A launcher from {@code LauncherFactory.create()} opens a session for
         * every call, and a session is not free (it loads the session and execution listeners
         * of the classpath).
         */
        Object openSession() throws Exception {
            return openSession == null ? null : openSession.invoke(null);
        }

        Object launcher(Object session) throws Exception {
            return session != null ? sessionLauncher.invoke(session) : create.invoke(null);
        }

        static void close(Object session) {
            if (session instanceof AutoCloseable c) {
                try {
                    c.close();
                } catch (Exception ignored) {
                    // a session listener that fails on close changes no outcome
                }
            }
        }

        List<Object> selectors(Class<?> testClass, Set<String> uniqueIds, Set<Method> methods) throws Exception {
            List<Object> out = new ArrayList<>();
            for (Method m : methods) out.add(selectMethod.invoke(null, testClass, m));
            out.addAll(uniqueIdSelectors(uniqueIds));
            return out;
        }

        List<Object> classAnd(Class<?> testClass, Set<String> uniqueIds) throws Exception {
            List<Object> out = new ArrayList<>();
            out.add(selectClass.invoke(null, testClass));
            out.addAll(uniqueIdSelectors(uniqueIds));
            return out;
        }

        private List<Object> uniqueIdSelectors(Set<String> uniqueIds) throws Exception {
            List<Object> out = new ArrayList<>();
            for (String id : uniqueIds) out.add(selectUniqueId.invoke(null, id));
            return out;
        }

        /** @param way the classes from the test class to the nested class that has the method */
        Object nestedMethod(List<Class<?>> way, Method method) throws Exception {
            return cl.loadClass("org.junit.platform.engine.discovery.DiscoverySelectors")
                    .getMethod("selectNestedMethod", List.class, Class.class, Method.class)
                    .invoke(null, way.subList(0, way.size() - 1), last(way), method);
        }

        /** Set while the Jupiter half of a class that has JUnit 4 tests too runs. */
        boolean withoutVintage;
        /** Set while the Vintage half of a mixed class runs through JUnit Platform for tag filtering. */
        boolean onlyVintage;
        private Method requestFilters;

        boolean hasTaskDiscoveryFilters() {
            return hasTaskTagOrEngineFilters();
        }

        static boolean hasTaskTagOrEngineFilters() {
            return hasProp(PROP_INCLUDE_TAGS)
                    || hasProp(PROP_EXCLUDE_TAGS)
                    || hasProp(PROP_INCLUDE_ENGINES)
                    || hasProp(PROP_EXCLUDE_ENGINES);
        }

        static boolean isVintageExcluded() {
            for (String e : decodePropList(PROP_EXCLUDE_ENGINES)) {
                if ("junit-vintage".equals(e)) return true;
            }
            String[] inc = decodePropList(PROP_INCLUDE_ENGINES);
            if (inc.length > 0) {
                for (String e : inc) {
                    if ("junit-vintage".equals(e)) return false;
                }
                return true;
            }
            return false;
        }

        private static boolean hasProp(String name) {
            String v = System.getProperty(name);
            return v != null && !v.isBlank();
        }

        private static String[] decodePropList(String name) {
            String v = System.getProperty(name);
            if (v == null || v.isBlank()) return new String[0];
            try {
                String decoded = new String(
                        java.util.Base64.getDecoder().decode(v.trim()), java.nio.charset.StandardCharsets.UTF_8);
                List<String> out = new ArrayList<>();
                for (String line : decoded.split("\n")) {
                    if (!line.isBlank()) out.add(line);
                }
                return out.toArray(new String[0]);
            } catch (IllegalArgumentException e) {
                return new String[0];
            }
        }

        Object request(List<Object> selectors) throws Exception {
            return request(selectors, true);
        }

        Object request(List<Object> selectors, boolean applyTaskFilters) throws Exception {
            Object builder = newRequest.invoke(null);
            Object selArray = java.lang.reflect.Array.newInstance(selectorIface, selectors.size());
            for (int i = 0; i < selectors.size(); i++) java.lang.reflect.Array.set(selArray, i, selectors.get(i));
            requestSelectors.invoke(builder, selArray);
            List<Object> filterList = new ArrayList<>();
            if (withoutVintage) {
                filterList.add(cl.loadClass("org.junit.platform.launcher.EngineFilter")
                        .getMethod("excludeEngines", String[].class)
                        .invoke(null, (Object) new String[] {"junit-vintage"}));
            }
            if (onlyVintage) {
                filterList.add(cl.loadClass("org.junit.platform.launcher.EngineFilter")
                        .getMethod("includeEngines", String[].class)
                        .invoke(null, (Object) new String[] {"junit-vintage"}));
            }
            if (applyTaskFilters) {
                String[] incTags = decodePropList(PROP_INCLUDE_TAGS);
                if (incTags.length > 0) {
                    filterList.add(cl.loadClass("org.junit.platform.launcher.TagFilter")
                            .getMethod("includeTags", String[].class)
                            .invoke(null, (Object) incTags));
                }
                String[] excTags = decodePropList(PROP_EXCLUDE_TAGS);
                if (excTags.length > 0) {
                    filterList.add(cl.loadClass("org.junit.platform.launcher.TagFilter")
                            .getMethod("excludeTags", String[].class)
                            .invoke(null, (Object) excTags));
                }
                String[] incEng = decodePropList(PROP_INCLUDE_ENGINES);
                if (incEng.length > 0) {
                    filterList.add(cl.loadClass("org.junit.platform.launcher.EngineFilter")
                            .getMethod("includeEngines", String[].class)
                            .invoke(null, (Object) incEng));
                }
                String[] excEng = decodePropList(PROP_EXCLUDE_ENGINES);
                if (excEng.length > 0) {
                    filterList.add(cl.loadClass("org.junit.platform.launcher.EngineFilter")
                            .getMethod("excludeEngines", String[].class)
                            .invoke(null, (Object) excEng));
                }
            }
            if (!filterList.isEmpty()) {
                Class<?> filterIface = cl.loadClass("org.junit.platform.engine.Filter");
                Object filters = java.lang.reflect.Array.newInstance(filterIface, filterList.size());
                for (int i = 0; i < filterList.size(); i++) java.lang.reflect.Array.set(filters, i, filterList.get(i));
                if (requestFilters == null) {
                    requestFilters = newRequest.getReturnType().getMethod("filters", filters.getClass());
                }
                requestFilters.invoke(builder, filters);
            }
            return buildRequest.invoke(builder);
        }

        Object discover(Object launcher, Object request) throws Exception {
            return discover.invoke(launcher, request);
        }

        /** The unique ids that a discovery of their own fails on or finds nothing for. */
        Set<String> unresolvable(Object launcher, Set<String> uniqueIds) throws Exception {
            Set<String> out = new java.util.LinkedHashSet<>();
            for (String id : uniqueIds) {
                try {
                    Object plan = discover(launcher, request(uniqueIdSelectors(Set.of(id))));
                    if (!index(plan).nodes.containsKey(id)) out.add(id);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    out.add(id);
                }
            }
            return out;
        }

        Object summaryListener() throws Exception {
            return summaryListenerCls.getDeclaredConstructor().newInstance();
        }

        /**
         * Runs the plan that was discovered, so the classes are not discovered a second time.
         * A launcher without {@code execute(TestPlan, ...)} runs the request instead.
         */
        void execute(Object launcher, Object plan, Object request, Recorder recorder, Object summaryListener)
                throws Exception {
            Object listeners = java.lang.reflect.Array.newInstance(execListenerIface, 2);
            java.lang.reflect.Array.set(listeners, 0, summaryListener);
            java.lang.reflect.Array.set(listeners, 1, recorder.proxy);
            if (executePlan != null) {
                try {
                    executePlan.invoke(launcher, plan, listeners);
                    return;
                } catch (java.lang.reflect.InvocationTargetException e) {
                    // A launcher that will not run a plan it discovered refuses before anything runs
                    if (recorder.started) throw e;
                }
            }
            executeRequest.invoke(launcher, request, listeners);
        }

        long testsFound(Object summaryListener) throws Exception {
            return (long) testsFound.invoke(getSummary.invoke(summaryListener));
        }

        long containersFailed(Object summaryListener) throws Exception {
            return (long) containersFailed.invoke(getSummary.invoke(summaryListener));
        }

        List<String> failures(Object summaryListener, String className) throws Exception {
            List<String> out = new ArrayList<>();
            for (Object f : (List<?>) getFailures.invoke(getSummary.invoke(summaryListener))) {
                String display = String.valueOf(getDisplayName.invoke(failureIdentifier.invoke(f)));
                out.add(failureLine(className, display, failureException.invoke(f)));
            }
            return out;
        }

        private static String failureLine(String className, String display, Object exception) {
            return className + "#" + display + " -> " + exception;
        }

        /** What a plan holds, before anything ran. */
        Index index(Object plan) throws Exception {
            Index idx = new Index();
            for (Object root : (Iterable<?>) planRoots.invoke(plan)) {
                idx.add(node(root));
                for (Object d : (Iterable<?>) planDescendants.invoke(plan, root)) idx.add(node(d));
            }
            return idx;
        }

        Node node(Object identifier) throws Exception {
            String uid = String.valueOf(getUniqueId.invoke(identifier));
            Object parent = ((java.util.Optional<?>) getParentId.invoke(identifier)).orElse(null);
            boolean test = (boolean) isTest.invoke(identifier);
            Object source = ((java.util.Optional<?>) getSource.invoke(identifier)).orElse(null);
            String sourceClass = null;
            String sourceName = null;
            if (source != null && methodSourceCls.isInstance(source)) {
                sourceClass = (String) methodSourceClassName.invoke(source);
                sourceName = (String) methodSourceMethodName.invoke(source);
            } else if (source != null) {
                // ArchUnit's FieldSource, or the ClassSource of a container, which names no member
                sourceName = memberName(source, "getFieldName");
                sourceClass = memberName(source, "getClassName");
            }
            Node node = new Node(uid, parent == null ? null : String.valueOf(parent), test, sourceClass, sourceName);
            if (sourceName != null) node.displayName = String.valueOf(getDisplayName.invoke(identifier));
            return node;
        }

        private static String memberName(Object source, String getter) {
            try {
                Method m = source.getClass().getMethod(getter);
                m.setAccessible(true);
                Object v = m.invoke(source);
                return v == null ? null : String.valueOf(v);
            } catch (Throwable t) {
                return null;
            }
        }

        Recorder recorder(Index plan, String className) {
            return new Recorder(plan, className);
        }

        /** The node of an identifier the index has, or a new one for it. */
        private Node nodeIn(Index index, Object identifier) throws Exception {
            Node known = index.nodes.get(String.valueOf(getUniqueId.invoke(identifier)));
            return known != null ? known : index.addIfAbsent(node(identifier));
        }

        /** A {@code TestExecutionListener} that keeps what happened to every test and container. */
        final class Recorder implements java.lang.reflect.InvocationHandler {
            final Object proxy;
            private final Index seen;
            private final String className;
            volatile boolean started;

            Recorder(Index plan, String className) {
                this.seen = plan;
                this.className = className;
                this.proxy = java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[] {execListenerIface}, this);
            }

            @Override
            public Object invoke(Object self, Method method, Object[] args) throws Throwable {
                switch (method.getName()) {
                    case "equals":
                        return args != null && args.length == 1 && self == args[0];
                    case "hashCode":
                        return System.identityHashCode(self);
                    case "toString":
                        return "axiom outcome recorder";
                    default:
                        break;
                }
                try {
                    record(method.getName(), args);
                } catch (Throwable ignored) {
                    // What a listener throws is reported as the test's failure; never interfere
                }
                return null;
            }

            private synchronized void record(String event, Object[] args) throws Exception {
                switch (event) {
                    case "testPlanExecutionStarted" -> started = true;
                    case "dynamicTestRegistered" -> nodeIn(seen, args[0]);
                    case "executionStarted" -> {
                        started = true;
                        Node node = nodeIn(seen, args[0]);
                        node.started = true;
                        if (TIMED) node.startNs = System.nanoTime();
                    }
                    case "executionSkipped" -> nodeIn(seen, args[0]).skipped = true;
                    case "executionFinished" -> {
                        Node node = nodeIn(seen, args[0]);
                        node.status = String.valueOf(resultStatus.invoke(args[1]));
                        if (TIMED && node.started) node.nanos = System.nanoTime() - node.startNs;
                        if (TIMED && node.failed()) {
                            Object thrown = ((java.util.Optional<?>) resultThrowable.invoke(args[1])).orElse(null);
                            node.failure = failureLine(className, String.valueOf(getDisplayName.invoke(args[0])), thrown);
                        }
                    }
                    default -> {
                        // reporting entries, file entries, plan finished
                    }
                }
            }

            synchronized Index snapshot() {
                return seen;
            }
        }
    }

    /** One test or container of a plan, with what happened to it if it ran. */
    private static final class Node {
        final String uid;
        final String parent;
        final boolean test;
        final String sourceClass;
        final String sourceName;
        boolean started;
        boolean skipped;
        long startNs;
        long nanos;
        /** Its line in the class's failures; only recorded for XML. */
        String failure;
        /** SUCCESSFUL, ABORTED or FAILED once it finished. */
        String status;
        /** Set for nodes with a method or field source. */
        String displayName;

        Node(String uid, String parent, boolean test, String sourceClass, String sourceName) {
            this.uid = uid;
            this.parent = parent;
            this.test = test;
            this.sourceClass = sourceClass;
            this.sourceName = sourceName;
        }

        boolean failed() {
            return "FAILED".equals(status);
        }
    }

    /** The tests and containers of a plan (and, after a run, the dynamic ones), by unique id. */
    private static final class Index {
        final Map<String, Node> nodes = new java.util.LinkedHashMap<>();
        /** Children by parent unique id, built on first use once nothing is added any more. */
        private Map<String, List<String>> children;

        void add(Node node) {
            addIfAbsent(node);
        }

        Node addIfAbsent(Node node) {
            Node old = nodes.get(node.uid);
            if (old != null) return old;
            nodes.put(node.uid, node);
            children = null;
            return node;
        }

        /**
         * The nodes a requested test stands for: the node its unique id names and, for a
         * dynamic id, the node that produces it; or every node whose method is the requested
         * method of this class (or of a class it extends). A name of a parameterized test
         * ({@code adds[1]}) is matched by its method.
         *
         * @param anyClass match a member name in any class (ArchUnit rules can live in other classes)
         */
        Set<String> match(Requested spec, Class<?> testClass, boolean anyClass) {
            Set<String> out = new java.util.LinkedHashSet<>();
            if (spec.uniqueId() != null) {
                String id = staticUniqueId(spec.uniqueId());
                if (nodes.containsKey(id)) out.add(id);
                return out;
            }
            if (spec.isWholeClass()) {
                for (Node node : nodes.values()) {
                    if (node.sourceClass != null && node.sourceName == null && node.sourceClass.equals(testClass.getName())) {
                        out.add(node.uid);
                    }
                }
                return out;
            }
            String name = spec.methodName();
            String bare = bareName(name);
            if (spec.nestedClass() != null) {
                for (Node node : nodes.values()) {
                    if (spec.nestedClass().equals(node.sourceClass) && node.sourceName != null
                            && (node.sourceName.equals(name) || node.sourceName.equals(bare))) {
                        out.add(node.uid);
                    }
                }
                return out;
            }
            // A row of a JUnit 4 parameterized test (t[1], run by the vintage engine) is the row
            // itself when the run has it, not every row of its method
            Set<String> row = new java.util.LinkedHashSet<>();
            for (Node node : nodes.values()) {
                if (node.sourceName == null) continue;
                if (!node.sourceName.equals(name) && !node.sourceName.equals(bare)) continue;
                if (anyClass || inHierarchy(testClass, node.sourceClass)) {
                    out.add(node.uid);
                    if (!name.equals(bare) && (node.sourceName.equals(name) || name.equals(node.displayName))) row.add(node.uid);
                }
            }
            return row.isEmpty() ? out : row;
        }

        private static boolean inHierarchy(Class<?> testClass, String className) {
            if (className == null) return false;
            List<Class<?>> interfaces = new ArrayList<>();
            for (Class<?> c = testClass; c != null; c = c.getSuperclass()) {
                if (c.getName().equals(className)) return true;
                interfaces.addAll(Arrays.asList(c.getInterfaces()));
            }
            for (int i = 0; i < interfaces.size(); i++) {
                if (interfaces.get(i).getName().equals(className)) return true;
                interfaces.addAll(Arrays.asList(interfaces.get(i).getInterfaces()));
            }
            return false;
        }

        /** The nodes and every node under them, dynamic ones included. */
        Set<String> withDescendants(Set<String> uids) {
            if (children == null) {
                children = new HashMap<>();
                for (Node node : nodes.values()) {
                    if (node.parent != null) children.computeIfAbsent(node.parent, k -> new ArrayList<>()).add(node.uid);
                }
            }
            Set<String> out = new java.util.LinkedHashSet<>();
            java.util.ArrayDeque<String> todo = new java.util.ArrayDeque<>(uids);
            while (!todo.isEmpty()) {
                String uid = todo.poll();
                if (!out.add(uid)) continue;
                todo.addAll(children.getOrDefault(uid, List.of()));
            }
            return out;
        }

        private List<Node> ancestors(Set<String> uids) {
            List<Node> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String uid : uids) {
                Node node = nodes.get(uid);
                String parent = node == null ? null : node.parent;
                while (parent != null && seen.add(parent)) {
                    Node p = nodes.get(parent);
                    if (p == null) break;
                    out.add(p);
                    parent = p.parent;
                }
            }
            return out;
        }

        /** What the requested test came to, from the nodes it covers and the containers above them. */
        Outcome outcome(Set<String> covered, Set<String> matched) {
            int invocations = 0;
            long nanos = TIMED ? 0 : -1;
            List<String> failures = new ArrayList<>();
            boolean failed = false;
            boolean passed = false;
            boolean aborted = false;
            boolean skipped = false;
            boolean containerDone = false;
            for (String uid : covered) {
                Node node = nodes.get(uid);
                if (node == null) continue;
                if (node.test && node.started) {
                    invocations++;
                    nanos += node.nanos;
                }
                failed |= node.failed();
                if (node.failure != null) failures.add(node.failure);
                passed |= node.test && "SUCCESSFUL".equals(node.status);
                aborted |= "ABORTED".equals(node.status);
                skipped |= node.skipped;
                containerDone |= !node.test && matched.contains(uid) && "SUCCESSFUL".equals(node.status);
            }
            for (Node up : ancestors(matched)) {
                // @BeforeAll / @AfterAll / class initialization: the tests under it fail with it
                failed |= up.failed();
                if (up.failure != null) failures.add(up.failure);
                aborted |= "ABORTED".equals(up.status);
                skipped |= up.skipped;
            }
            if (failed) return new Outcome(FAILED, invocations, nanos, failures);
            if (passed) return new Outcome(PASSED, invocations, nanos);
            if (aborted) return new Outcome(ABORTED, invocations, nanos);
            if (skipped) return new Outcome(SKIPPED, invocations, nanos);
            // A @TestFactory or parameterized test that produced nothing, and did so successfully
            if (containerDone) return new Outcome(PASSED, invocations, nanos);
            // Discovered, yet nothing says it ran: never a pass
            return null;
        }

        /**
         * What the tests that no request claims came to, for the names that are gone: they
         * fail if one of those tests (or a container) failed, and are covered by the class if
         * at least one ran.
         */
        Outcome standInOutcome(Set<String> claimed) {
            int ran = 0;
            int standIns = 0;
            List<String> failures = new ArrayList<>();
            boolean passed = false;
            boolean failed = false;
            boolean skipped = false;
            boolean aborted = false;
            boolean claimedPassed = false;
            boolean claimedFailed = false;
            boolean claimedAborted = false;
            for (Node node : nodes.values()) {
                if (node.test && node.started) ran++;
                if (claimed.contains(node.uid)) {
                    // A requested factory or template that failed fails too, not only its tests
                    claimedFailed |= node.failed();
                    if (node.test) {
                        claimedPassed |= "SUCCESSFUL".equals(node.status);
                        claimedAborted |= "ABORTED".equals(node.status);
                    }
                }
                // A claimed node (a requested test, or a requested factory and what it made) has its own outcome
                if (claimed.contains(node.uid)) continue;
                if (node.test && node.started) standIns++;
                passed |= node.test && "SUCCESSFUL".equals(node.status);
                failed |= node.failed();
                if (node.failure != null) failures.add(node.failure);
                skipped |= node.skipped;
                aborted |= "ABORTED".equals(node.status);
            }
            if (failed) return new Outcome(FAILED, standIns, -1, failures);
            // Covered only if a test that stands in for it passed: one that only aborted proves nothing
            if (passed) return new Outcome(CLASS, standIns);
            // Nothing passed in its place: what replaced it aborted or is disabled, or an assumption in @BeforeAll stopped the class
            if (aborted) return new Outcome(ABORTED, standIns);
            if (skipped) return new Outcome(SKIPPED, standIns);
            // Every test of the class was asked for by name and ran (a rename whose new name is selected
            // too): the gone names come to what those came to
            if (ran > 0) {
                if (claimedFailed) return new Outcome(FAILED, 0);
                if (claimedPassed) return new Outcome(CLASS, 0);
                return new Outcome(claimedAborted ? ABORTED : SKIPPED, 0);
            }
            return null;
        }

        /** Failed tests and containers that are neither claimed nor above anything claimed. */
        int failuresOutside(Set<String> claimed) {
            Set<String> above = new HashSet<>();
            for (Node up : ancestors(claimed)) above.add(up.uid);
            int n = 0;
            for (Node node : nodes.values()) {
                if (node.failed() && !claimed.contains(node.uid) && !above.contains(node.uid)) n++;
            }
            return n;
        }
    }

    /**
     * A unique id without its segments that only exist while the tests run (the invocations
     * of a parameterized test, the tests of a {@code @TestFactory}). Their numbers shift when
     * a row is added or removed, so {@code #3} may be gone and {@code #1} may be another test
     * than the one that was recorded: the method that produces them is what gets run.
     */
    public static String staticUniqueId(String uniqueId) {
        int cut = uniqueId.length();
        for (String dynamic : new String[] {"/[dynamic-test:", "/[dynamic-container:", "/[test-template-invocation:"}) {
            int at = uniqueId.indexOf(dynamic);
            if (at >= 0 && at < cut) cut = at;
        }
        return uniqueId.substring(0, cut);
    }

    /** What every note about names that no longer exist in their class contains (also the JUnit 4 helper's). */
    static final String GONE_MARKER = "requested test name(s) are not in the class any more";

    /** The text of the note for requested names that no longer exist in their class. */
    static String goneNote(String className, List<String> names, int ranInstead) {
        int shown = Math.min(3, names.size());
        return className + ": " + names.size() + " requested test name(s) are not in the class any more "
                + names.subList(0, shown) + (names.size() > shown ? " ..." : "")
                + "; its " + ranInstead + " current test(s) were run instead";
    }

    private static List<Method> methodsNamed(Class<?> testClass, String name) {
        List<Method> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<Class<?>> interfaces = new ArrayList<>();
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            addNamed(c, name, seen, out);
            interfaces.addAll(Arrays.asList(c.getInterfaces()));
        }
        // Default @Test methods of interfaces (Jupiter runs them in the class that implements them)
        for (int i = 0; i < interfaces.size(); i++) {
            Class<?> itf = interfaces.get(i);
            addNamed(itf, name, seen, out);
            interfaces.addAll(Arrays.asList(itf.getInterfaces()));
        }
        return out;
    }

    private static void addNamed(Class<?> c, String name, Set<String> seen, List<Method> out) {
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name) && !m.isSynthetic() && !m.isBridge()
                    && seen.add(Arrays.toString(m.getParameterTypes()))) {
                out.add(m);
            }
        }
    }

    private static boolean isArchUnitClass(Class<?> testClass, List<Requested> specs) {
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
        for (Requested s : specs) {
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

    private static boolean hasRunWith(Class<?> testClass) {
        // getAnnotations includes what a superclass passes on (@RunWith is @Inherited)
        for (var ann : testClass.getAnnotations()) {
            if ("org.junit.runner.RunWith".equals(ann.annotationType().getName())) return true;
        }
        return false;
    }

    private static boolean isJunit3Class(Class<?> testClass) {
        for (Class<?> c = testClass; c != null; c = c.getSuperclass()) {
            if ("junit.framework.TestCase".equals(c.getName())) return true;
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

    /**
     * Whether the class has a JUnit 4 test. JUnit 4 also runs a {@code @Test} method of a
     * superclass that the class overrides without annotations, so superclasses are read too.
     */
    private static boolean hasJunit4Tests(Class<?> testClass) {
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isPublic(m.getModifiers()) && hasAnnotation(m.getAnnotations(), "org.junit.Test")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether JUnit 4 runs this method: it, or a method of a superclass that it overrides, has {@code @Test}. */
    private static boolean isJunit4Test(Class<?> testClass, Method m) {
        for (Class<?> c = testClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method declared = c.getDeclaredMethod(m.getName(), m.getParameterTypes());
                if (hasAnnotation(declared.getAnnotations(), "org.junit.Test")) return true;
            } catch (NoSuchMethodException notHere) {
                // not declared at this level
            }
        }
        return false;
    }

    private static void jupiterDirect(Class<?> testClass, List<Requested> specs, Tally tally) {
        List<Method> beforeEach = new ArrayList<>();
        List<Method> afterEach = new ArrayList<>();
        for (Method m : testClass.getDeclaredMethods()) {
            for (var ann : m.getAnnotations()) {
                String n = ann.annotationType().getName();
                if ("org.junit.jupiter.api.BeforeEach".equals(n)) { m.setAccessible(true); beforeEach.add(m); }
                if ("org.junit.jupiter.api.AfterEach".equals(n)) { m.setAccessible(true); afterEach.add(m); }
            }
        }
        boolean classDisabled = hasAnnotation(testClass.getAnnotations(), "org.junit.jupiter.api.Disabled");
        for (int i = 0; i < specs.size(); i++) {
            Requested spec = specs.get(i);
            Method declared = null;
            try {
                declared = testClass.getDeclaredMethod(spec.methodName());
            } catch (NoSuchMethodException ignored) {
                // reported as the failure of the call below
            }
            if (classDisabled || (declared != null && hasAnnotation(declared.getAnnotations(), "org.junit.jupiter.api.Disabled"))) {
                tally.outcomes[i] = new Outcome(SKIPPED, 0);
                continue;
            }
            // The test's own failure (or @BeforeEach's) comes first; one from @AfterEach only counts without it
            long start = TIMED ? System.nanoTime() : 0;
            Throwable thrown = null;
            Object inst = null;
            try {
                inst = testClass.getDeclaredConstructor().newInstance();
                for (Method b : beforeEach) b.invoke(inst);
                Method tm = testClass.getDeclaredMethod(spec.methodName());
                tm.setAccessible(true);
                tm.invoke(inst);
            } catch (Throwable t) {
                thrown = t;
            }
            if (inst != null) {
                for (Method a : afterEach) {
                    try {
                        a.invoke(inst);
                    } catch (Throwable t) {
                        // As Jupiter does: the first failure wins, but a failure replaces an abort
                        if (thrown == null) {
                            thrown = t;
                        } else if (isAbort(thrown) && !isAbort(t)) {
                            t.addSuppressed(thrown);
                            thrown = t;
                        } else {
                            thrown.addSuppressed(t);
                        }
                    }
                }
            }
            long nanos = TIMED ? System.nanoTime() - start : -1;
            if (thrown == null) {
                tally.outcomes[i] = new Outcome(PASSED, 1, nanos);
            } else {
                Throwable t = thrown;
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                if (isAbort(t)) {
                    // A failed assumption stops the test; it is no failure
                    tally.outcomes[i] = new Outcome(ABORTED, 1, nanos);
                    continue;
                }
                tally.outcomes[i] = new Outcome(FAILED, 1, nanos);
                tally.failures.add(spec.id() + " -> " + cause);
            }
        }
    }

    /** A failed assumption, as a reflective call throws it. */
    private static boolean isAbort(Throwable t) {
        Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        return isA(cause.getClass(), "org.opentest4j.TestAbortedException");
    }

    private static boolean hasAnnotation(java.lang.annotation.Annotation[] annotations, String name) {
        for (var ann : annotations) {
            if (name.equals(ann.annotationType().getName())) return true;
        }
        return false;
    }

    private static boolean isA(Class<?> c, String name) {
        for (; c != null; c = c.getSuperclass()) {
            if (name.equals(c.getName())) return true;
        }
        return false;
    }
}
