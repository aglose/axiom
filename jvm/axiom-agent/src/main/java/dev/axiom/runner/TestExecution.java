package dev.axiom.runner;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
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

    /** One requested test: {@code fqcn#method}, or a JUnit Platform unique id with its class. */
    public record Requested(String className, String methodName, String uniqueId) {
        public String id() {
            return uniqueId != null ? uniqueId : (className + "#" + methodName);
        }
    }

    /**
     * What running the requested tests of one class gave.
     *
     * @param failures one {@code id -> reason} line per failure
     * @param notes things that are not failures but must not go unseen, for example a requested
     *     name that no longer exists and was covered by running the whole class
     */
    public record ClassResult(int passed, int failed, List<String> failures, List<String> notes) {}

    /** Parses either {@code fqcn#method} or a JUnit Platform unique id ({@code [engine:...]}); null if neither. */
    public static Requested parse(String rawId) {
        if (rawId == null || rawId.isBlank()) return null;
        if (rawId.startsWith("[engine:")) {
            Matcher m = UNIQUE_ID_CLASS.matcher(rawId);
            if (!m.find()) return null;
            return new Requested(m.group(1), "", rawId);
        }
        int hash = rawId.indexOf('#');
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
        Tally tally = new Tally();
        try {
            Class<?> testClass = cl.loadClass(className);
            boolean hasUniqueIds = specs.stream().anyMatch(s -> s.uniqueId() != null);
            boolean isArchUnit = isArchUnitClass(testClass, specs);
            // A class with @RunWith is a JUnit 4 class whatever its members look like: an ArchUnit
            // class of archunit-junit4 has only @ArchTest fields, a JUnit 3 class only testX methods
            boolean runWith = hasRunWith(testClass);
            boolean hasJunit4 = hasClass(cl, "org.junit.runner.JUnitCore")
                    && (hasJunit4Tests(testClass) || runWith || isJunit3Class(testClass));
            boolean hasJunitPlatform = hasClass(cl, "org.junit.platform.launcher.core.LauncherFactory");

            if (hasJunitPlatform && (hasUniqueIds || (isArchUnit && !runWith) || !hasJunit4)) {
                viaJUnitPlatform(cl, testClass, specs, isArchUnit, tally);
            } else if (hasJunit4) {
                viaJUnit4(cl, testClass, specs, tally);
            } else {
                jupiterDirect(testClass, specs, tally);
            }
        } catch (Throwable t) {
            // Whatever was counted before the engine gave up is not trustworthy
            tally = new Tally();
            tally.failed = specs.size();
            tally.failures.add(className + " -> " + t);
        }
        return new ClassResult(tally.passed, tally.failed, tally.failures, tally.notes);
    }

    private static final class Tally {
        int passed;
        int failed;
        final List<String> failures = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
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
        for (int i = 0; i < results.length; i++) {
            if (results[i] == null) {
                tally.passed++;
            } else {
                tally.failed++;
                tally.failures.add(specs.get(i).id() + " -> " + results[i]);
            }
        }
        tally.notes.addAll(Arrays.asList(out[1]));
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
     * Drops this thread's JUnit 4 helper if it belongs to {@code moduleLoader}. The helper's
     * class loader is a child of the module's, so while a thread holds the helper the module's
     * loader and every class it defined cannot be collected.
     */
    static void forget(ClassLoader moduleLoader) {
        Object[] cached = JUNIT4_HELPER.get();
        if (cached != null && cached[0] == moduleLoader) {
            JUNIT4_HELPER.remove();
        }
    }

    /** Runs Jupiter, ArchUnit ({@code @ArchTest} fields) and {@code [engine:...]} unique ids through the JUnit Platform launcher. */
    private static void viaJUnitPlatform(
            ClassLoader cl, Class<?> testClass, List<Requested> specs, boolean isArchUnit, Tally tally)
            throws Exception {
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
        // Requested names that are no method of the class any more (renamed or removed since
        // the ids were recorded): the whole class runs instead, which covers whatever replaced them
        List<String> gone = new ArrayList<>();
        Set<String> uniqueIds = new java.util.LinkedHashSet<>();
        Method selectClass = selectorsCls.getMethod("selectClass", Class.class);
        if (isArchUnit) {
            // ArchUnit @ArchTest fields are discovered at the class level by ArchUnitTestEngine
            selectors.add(selectClass.invoke(null, testClass));
        } else {
            Method selectUniqueId = selectorsCls.getMethod("selectUniqueId", String.class);
            Method selectByMethod = selectorsCls.getMethod("selectMethod", Class.class, Method.class);
            for (Requested spec : specs) {
                if (spec.uniqueId() != null) {
                    String id = staticUniqueId(spec.uniqueId());
                    if (uniqueIds.add(id)) selectors.add(selectUniqueId.invoke(null, id));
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
                    gone.add(spec.methodName());
                } else {
                    for (Method m : named) selectors.add(selectByMethod.invoke(null, testClass, m));
                }
            }
            if (!gone.isEmpty()) {
                selectors.clear();
                selectors.add(selectClass.invoke(null, testClass));
                for (String id : uniqueIds) selectors.add(selectUniqueId.invoke(null, id));
            }
        }

        Object launcher = launcherFactoryCls.getMethod("create").invoke(null);
        Object request = discoveryRequest(reqBuilderCls, selectorIface, selectors);
        if (!uniqueIds.isEmpty()) {
            // A unique id that names nothing any more is dropped by the engines without a word
            // (or, by the vintage engine, turned into a failing initializationError). Ask what
            // the ids resolve to first; for those that are gone, the whole class runs instead.
            Set<String> discovered = discoveredUniqueIds(cl, launcherIface, discoveryReqIface, testIdentifierCls, launcher, request);
            List<String> stale = new ArrayList<>();
            for (String id : uniqueIds) {
                if (!discovered.contains(id)) stale.add(id);
            }
            if (!stale.isEmpty()) {
                gone.addAll(stale);
                List<Object> again = new ArrayList<>();
                again.add(selectClass.invoke(null, testClass));
                Method selectUniqueId = selectorsCls.getMethod("selectUniqueId", String.class);
                for (String id : uniqueIds) {
                    if (!stale.contains(id)) again.add(selectUniqueId.invoke(null, id));
                }
                request = discoveryRequest(reqBuilderCls, selectorIface, again);
            }
        }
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
        tally.passed += (int) succeeded;
        tally.failed += (int) (failed + containersFailed);
        List<?> failList = (List<?>) summaryIface.getMethod("getFailures").invoke(summary);
        Method getTestIdentifier = failureIface.getMethod("getTestIdentifier");
        Method getException = failureIface.getMethod("getException");
        Method getDisplayName = testIdentifierCls.getMethod("getDisplayName");
        for (Object f : failList) {
            String display = String.valueOf(getDisplayName.invoke(getTestIdentifier.invoke(f)));
            tally.failures.add(testClass.getName() + "#" + display + " -> " + getException.invoke(f));
        }
        if (found == 0L && containersFailed == 0L) {
            // Fail closed: nothing at all was discovered for what was requested
            tally.failed += specs.size();
            tally.failures.add(testClass.getName() + " -> JUnit Platform discovered 0 tests for "
                    + specs.size() + " requested id(s), first: " + specs.get(0).id());
        } else if (!gone.isEmpty()) {
            tally.notes.add(goneNote(testClass.getName(), gone, (int) found));
        }
    }

    private static Object discoveryRequest(Class<?> reqBuilderCls, Class<?> selectorIface, List<Object> selectors)
            throws Exception {
        Object builder = reqBuilderCls.getMethod("request").invoke(null);
        Object selArray = java.lang.reflect.Array.newInstance(selectorIface, selectors.size());
        for (int i = 0; i < selectors.size(); i++) {
            java.lang.reflect.Array.set(selArray, i, selectors.get(i));
        }
        reqBuilderCls.getMethod("selectors", selArray.getClass()).invoke(builder, selArray);
        return reqBuilderCls.getMethod("build").invoke(builder);
    }

    /** The unique ids of everything a request resolves to before anything runs. */
    private static Set<String> discoveredUniqueIds(
            ClassLoader cl, Class<?> launcherIface, Class<?> discoveryReqIface, Class<?> testIdentifierCls,
            Object launcher, Object request) throws Exception {
        Class<?> planCls = cl.loadClass("org.junit.platform.launcher.TestPlan");
        Object plan = launcherIface.getMethod("discover", discoveryReqIface).invoke(launcher, request);
        Method getUniqueId = testIdentifierCls.getMethod("getUniqueId");
        Method getDescendants = planCls.getMethod("getDescendants", testIdentifierCls);
        Set<String> ids = new HashSet<>();
        for (Object root : (Iterable<?>) planCls.getMethod("getRoots").invoke(plan)) {
            ids.add(String.valueOf(getUniqueId.invoke(root)));
            for (Object d : (Iterable<?>) getDescendants.invoke(plan, root)) {
                ids.add(String.valueOf(getUniqueId.invoke(d)));
            }
        }
        return ids;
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
        for (Requested spec : specs) {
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
                tally.passed++;
            } catch (Throwable t) {
                tally.failed++;
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                tally.failures.add(spec.id() + " -> " + cause);
            }
        }
    }
}
