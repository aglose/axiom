package dev.axiom.runner.junit4;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.runner.Description;
import org.junit.runner.Request;
import org.junit.runner.Runner;
import org.junit.runner.manipulation.Filter;
import org.junit.runner.manipulation.Filterable;
import org.junit.runner.manipulation.NoTestsRemainException;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runner.notification.RunNotifier;

/**
 * Runs the selected tests of ONE JUnit 4 class in a single pass, the way Gradle does: one
 * runner, one filter, one {@code runner.run(notifier)}. Class-level fixtures run once and the
 * methods run in JUnit's own order.
 *
 * <p>This class links against JUnit 4, which only exists on a target module's test classpath.
 * {@link dev.axiom.runner.AxiomRunner} therefore never references it directly: it defines it
 * from its bytes in a loader whose parent is the module's class loader, and calls
 * {@link #run} reflectively. Only JDK types cross that boundary.
 */
public final class Junit4ClassRun {

    private Junit4ClassRun() {}

    /**
     * How a requested name finds its test:
     * <ol>
     *   <li><b>Exactly</b>, by {@code Description.getMethodName()}.</li>
     *   <li><b>Through its parent.</b> Some runners offer the filter a different description
     *       than the one they later run: JUnitParams offers the Java method ({@code adds}) and
     *       only then expands it to {@code adds(1, 2, 3) [0]}, or to whatever
     *       {@code @TestCaseName} says, which need not contain the method name at all. The
     *       runner's own description tree lists the expanded names under their method, so every
     *       ancestor of a requested test is let through too.</li>
     *   <li><b>By method, when the name is gone.</b> A requested name that the runner does not
     *       list (a parameter row that was edited, or a name with a hash code or timestamp in
     *       it) is replaced by every test that shares its method name, and the request fails if
     *       any of them fails.</li>
     *   <li><b>By class, when the method is gone too.</b> A name that nothing in the class
     *       shares a method with was renamed or removed after the ids were recorded, or comes
     *       from a runner whose names cannot be predicted. The rest of the class is then run
     *       as well, which covers whatever the name stands for now, and the request fails only
     *       if one of those tests fails. A note says so. Only a class with no tests at all is
     *       "not found".</li>
     * </ol>
     *
     * @param methodNames requested tests, exactly as {@code Description.getMethodName()} names them
     * @return three arrays: one entry per requested name ({@code null} if it passed or was
     *     skipped by {@code @Ignore} / an assumption, otherwise the failure text); the notes; and
     *     one entry per requested name saying what it came to, {@code kind \t invocations} with
     *     kind {@code passed}, {@code failed}, {@code skipped} ({@code @Ignore}), {@code aborted}
     *     (a failed assumption) or {@code class} (the name is gone, the rest of the class ran)
     */
    public static String[][] runDetailed(Class<?> testClass, String[] methodNames) {
        List<String> notes = new ArrayList<>();
        if (methodNames.length == 1 && methodNames[0].isEmpty()) {
            // A custom runner may generate all its children at run time.
            org.junit.runner.Result result = new org.junit.runner.JUnitCore().run(testClass);
            int count = result.getRunCount();
            String error = result.wasSuccessful() ? null : result.getFailures().toString();
            if (count == 0 && result.getIgnoreCount() == 0 && error == null) error = "JUnit 4 ran no tests";
            String status = error != null ? "failed" : count == 0 ? "skipped" : "passed";
            return new String[][] { {error}, {}, {outcome(status, count)} };
        }
        String[] outcomes = new String[methodNames.length];
        String[] results = run(testClass, methodNames, notes, outcomes);
        return new String[][] {results, notes.toArray(new String[0]), outcomes};
    }

    /** {@link #runDetailed} without the notes. */
    public static String[] run(Class<?> testClass, String[] methodNames) {
        return run(testClass, methodNames, new ArrayList<>(), new String[methodNames.length]);
    }

    private static String[] run(Class<?> testClass, String[] methodNames, List<String> notes, String[] outcomes) {
        final Set<String> wanted = new HashSet<>();
        // Names the filter lets through. Tests that run without having been requested are
        // simply not reported.
        final Set<String> accept = new HashSet<>();
        for (String n : methodNames) {
            wanted.add(n);
            accept.add(n);
            accept.add(bareMethodName(n));
        }

        Runner runner = Request.aClass(testClass).getRunner();

        // What the runner says it will run: each test name with the names of its ancestors
        final Map<String, Set<String>> ancestorsOfTest = new HashMap<>();
        try {
            collectTests(runner.getDescription(), new ArrayList<>(), ancestorsOfTest);
        } catch (Throwable ignored) {
            // A runner that cannot describe itself is matched by exact and bare names only
        }
        // Requested names the runner does not list, by method name: matched per method (3.)
        final Set<String> renamedMethods = new HashSet<>();
        for (String n : methodNames) {
            Set<String> ancestors = ancestorsOfTest.get(n);
            if (ancestors != null) {
                accept.addAll(ancestors);
            } else if (!ancestorsOfTest.isEmpty()) {
                renamedMethods.add(bareMethodName(n));
            }
        }

        final Map<String, String> failed = Collections.synchronizedMap(new HashMap<>());
        final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
        // Tests that ran in place of a requested name that no longer exists, by method name
        final Set<String> stoodIn = Collections.synchronizedSet(new HashSet<>());
        final Map<String, String> stoodInFailed = Collections.synchronizedMap(new HashMap<>());
        // How often each test name started (a test that is only ignored never starts), what
        // ran in place of each requested method that is gone, and which names were ignored or
        // stopped on an assumption
        final Map<String, Integer> startedCount = Collections.synchronizedMap(new HashMap<>());
        final Map<String, Integer> abortedCount = Collections.synchronizedMap(new HashMap<>());
        final Map<String, Integer> stoodInCount = Collections.synchronizedMap(new HashMap<>());
        final Map<String, Integer> stoodInAborted = Collections.synchronizedMap(new HashMap<>());
        final List<String> classLevelFailures = Collections.synchronizedList(new ArrayList<>());
        final boolean[] classSkipped = {false};
        // Tests the first pass let through, as the runner described them before the run
        final Set<Description> acceptedByFilter = Collections.synchronizedSet(new HashSet<>());
        // First failure of a test nobody asked for by name; it only counts for names that are gone (4.)
        final String[] firstUnrequestedFailure = {null};

        boolean anyMatch = true;
        try {
            new Filter() {
                @Override
                public boolean shouldRun(Description d) {
                    if (d.isTest()) {
                        String name = d.getMethodName();
                        boolean run = accept.contains(name)
                                || (name != null && renamedMethods.contains(bareMethodName(name)));
                        if (run) acceptedByFilter.add(d);
                        return run;
                    }
                    for (Description child : d.getChildren()) {
                        if (shouldRun(child)) return true;
                    }
                    return false;
                }

                @Override
                public String describe() {
                    return "axiom selection";
                }
            }.apply(runner);
        } catch (NoTestsRemainException e) {
            anyMatch = false;
        }

        final boolean timed = Boolean.getBoolean("axiom.worker.xml");
        final Map<Description, Long> starts = timed ? Collections.synchronizedMap(new HashMap<>()) : null;
        final Map<String, Long> elapsed = timed ? Collections.synchronizedMap(new HashMap<>()) : null;
        if (anyMatch) {
            RunNotifier notifier = new RunNotifier();
            notifier.addListener(new RunListener() {
                private void started(String name) {
                    seen.add(name);
                    if (!wanted.contains(name)) stoodIn.add(bareMethodName(name));
                }

                @Override
                public void testFinished(Description d) {
                    if (!timed) return;
                    Long start = starts.remove(d);
                    String name = d.getMethodName();
                    if (start != null && name != null) {
                        elapsed.merge(wanted.contains(name) ? name : bareMethodName(name),
                                System.nanoTime() - start, Long::sum);
                    }
                }

                @Override
                public void testStarted(Description d) {
                    if (timed) starts.put(d, System.nanoTime());
                    String name = d.getMethodName();
                    if (name != null) {
                        started(name);
                        startedCount.merge(name, 1, Integer::sum);
                        if (!wanted.contains(name)) stoodInCount.merge(bareMethodName(name), 1, Integer::sum);
                    }
                }

                @Override
                public void testIgnored(Description d) {
                    if (d.getMethodName() != null) {
                        started(d.getMethodName());
                    } else {
                        classSkipped[0] = true;
                    }
                }

                @Override
                public void testAssumptionFailure(Failure f) {
                    String name = f.getDescription().getMethodName();
                    if (name != null) {
                        started(name);
                        abortedCount.merge(name, 1, Integer::sum);
                        if (!wanted.contains(name)) stoodInAborted.merge(bareMethodName(name), 1, Integer::sum);
                    } else {
                        classSkipped[0] = true;
                    }
                }

                @Override
                public void testFailure(Failure f) {
                    String name = f.getDescription().getMethodName();
                    if (name != null && wanted.contains(name)) {
                        failed.putIfAbsent(name, String.valueOf(f));
                    } else if (name == null || "initializationError".equals(name)) {
                        // @BeforeClass / @AfterClass / @ClassRule, or the runner could not be built
                        classLevelFailures.add(String.valueOf(f));
                    } else {
                        stoodInFailed.putIfAbsent(bareMethodName(name), String.valueOf(f));
                        synchronized (firstUnrequestedFailure) {
                            if (firstUnrequestedFailure[0] == null) firstUnrequestedFailure[0] = String.valueOf(f);
                        }
                    }
                }
            });
            try {
                runner.run(notifier);
            } catch (Throwable t) {
                classLevelFailures.add(String.valueOf(t));
            }
        }

        String[] out = new String[methodNames.length];
        // Requested names that nothing ran for, not even another test of the same method
        List<Integer> gone = new ArrayList<>();
        for (int i = 0; i < methodNames.length; i++) {
            String n = methodNames[i];
            String failure = failed.get(n);
            int started = startedCount.getOrDefault(n, 0);
            if (failure != null) {
                out[i] = failure;
                outcomes[i] = outcome("failed", Math.max(1, started));
            } else if (!classLevelFailures.isEmpty()) {
                out[i] = classLevelFailures.get(0);
                outcomes[i] = outcome("failed", started);
            } else if (seen.contains(n)) {
                // An assumption fails after the test started; @Ignore never starts it
                outcomes[i] = ranAs(started, abortedCount.getOrDefault(n, 0));
            } else {
                String method = bareMethodName(n);
                if (stoodInFailed.containsKey(method)) {
                    out[i] = stoodInFailed.get(method);
                    outcomes[i] = outcome("failed", Math.max(1, stoodInCount.getOrDefault(method, 0)));
                } else if (stoodIn.contains(method)) {
                    // Another name of the same method ran in its place (a parameter row that was edited)
                    outcomes[i] = ranAs(stoodInCount.getOrDefault(method, 0), stoodInAborted.getOrDefault(method, 0));
                } else if (classSkipped[0]) {
                    // @Ignore on the class, or an assumption in @BeforeClass: nothing of it ran
                    outcomes[i] = outcome("skipped", 0);
                } else {
                    gone.add(i);
                }
            }
        }
        if (timed) {
            for (int i = 0; i < methodNames.length; i++) {
                String name = methodNames[i];
                Long ns = elapsed.getOrDefault(name, elapsed.get(bareMethodName(name)));
                if (ns != null && outcomes[i] != null) outcomes[i] += "\t" + ns;
            }
        }
        if (gone.isEmpty()) return out;

        // 4. The name is gone and so is its method: let the rest of the class stand in for it.
        boolean ranInFirstPass = !seen.isEmpty() || classSkipped[0];
        RestOfClass rest;
        if (anyMatch && !(runner instanceof Filterable)) {
            // The runner ignored the filter, so the first pass already was the whole class: its
            // tests that nobody asked for by name are what stood in
            int standIns = 0;
            int passedTests = 0;
            int abortedTests = 0;
            synchronized (seen) {
                for (String n : seen) {
                    if (wanted.contains(n)) continue;
                    standIns++;
                    int started = startedCount.getOrDefault(n, 0);
                    int aborted = abortedCount.getOrDefault(n, 0);
                    if (aborted > 0) abortedTests++;
                    if (started > aborted && !stoodInFailed.containsKey(bareMethodName(n))) passedTests++;
                }
            }
            rest = new RestOfClass(standIns, passedTests, abortedTests, firstUnrequestedFailure[0]);
        } else {
            rest = runRestOfClass(testClass, acceptedByFilter);
        }
        String verdict;
        // What the gone names come to when no verdict fails them: covered by the class only if a
        // test that ran in their place passed; one that was ignored or stopped by an assumption proves nothing
        String kind = "class";
        if (rest.failure != null) {
            verdict = "the requested name is not in " + testClass.getName()
                    + " any more; its other tests were run instead and one failed: " + rest.failure;
        } else if (!ranInFirstPass && rest.started == 0 && rest.aborted == 0) {
            // Fail closed: a class that runs no test at all proves nothing
            verdict = "No tests found matching %s in " + testClass.getName() + sample(ancestorsOfTest.keySet());
        } else if (rest.passed > 0) {
            verdict = null;
        } else if (rest.started > 0 || rest.aborted > 0) {
            // What ran in their place was ignored or stopped by an assumption (a class-level one too)
            verdict = null;
            kind = rest.aborted > 0 ? "aborted" : "skipped";
        } else {
            // Every test of the class was asked for by name: the gone names come to what those came to
            verdict = null;
            boolean anyPassed = false;
            boolean anyAborted = false;
            String firstFailure = null;
            for (int i = 0; i < methodNames.length; i++) {
                if (gone.contains(i) || outcomes[i] == null) continue;
                if (outcomes[i].startsWith("failed\t")) {
                    if (firstFailure == null) firstFailure = out[i] != null ? out[i] : methodNames[i];
                }
                anyPassed |= outcomes[i].startsWith("passed\t");
                anyAborted |= outcomes[i].startsWith("aborted\t");
            }
            if (firstFailure != null) {
                verdict = "the requested name is not in " + testClass.getName()
                        + " any more; the class's other tests were run and one failed: " + firstFailure;
            } else if (!anyPassed) {
                kind = anyAborted ? "aborted" : "skipped";
            }
        }
        List<String> goneNames = new ArrayList<>();
        for (int i : gone) {
            goneNames.add(methodNames[i]);
            out[i] = verdict == null ? null : verdict.replace("%s", methodNames[i]);
            outcomes[i] = outcome(verdict == null ? kind : "failed", rest.started);
        }
        if (verdict == null && "class".equals(kind)) {
            int shown = Math.min(3, goneNames.size());
            notes.add(testClass.getName() + ": " + goneNames.size()
                    + " requested test name(s) are not in the class any more " + goneNames.subList(0, shown)
                    + (goneNames.size() > shown ? " ..." : "") + "; its other " + rest.started
                    + " test(s) were run instead");
        }
        return out;
    }

    /** How many tests of the second pass started, and the first failure among them. */
    private static final class RestOfClass {
        /** Tests that started or were ignored. */
        final int started;
        /** Tests that started and neither failed nor were stopped by an assumption. */
        final int passed;
        /** Tests stopped by an assumption. */
        final int aborted;
        final String failure;

        RestOfClass(int started, int passed, int aborted, String failure) {
            this.started = started;
            this.passed = passed;
            this.aborted = aborted;
            this.failure = failure;
        }
    }

    /** Runs every test of the class that the first pass did not let through. */
    private static RestOfClass runRestOfClass(Class<?> testClass, final Set<Description> alreadyRun) {
        // Tests that started or were ignored; tests that started; tests (or classes) stopped by an
        // assumption; tests that failed. Counted per test, since a class-level event pairs with no start
        final int[] started = {0};
        // Counted per event: parameterized rows may have equal Descriptions
        final Map<Description, Integer> ran = Collections.synchronizedMap(new HashMap<>());
        final Map<Description, Integer> stopped = Collections.synchronizedMap(new HashMap<>());
        final Set<Description> failedTests = Collections.synchronizedSet(new HashSet<>());
        final String[] failure = {null};
        try {
            Runner runner = Request.aClass(testClass).getRunner();
            new Filter() {
                @Override
                public boolean shouldRun(Description d) {
                    if (d.isTest()) return !alreadyRun.contains(d);
                    for (Description child : d.getChildren()) {
                        if (shouldRun(child)) return true;
                    }
                    return false;
                }

                @Override
                public String describe() {
                    return "axiom: rest of the class";
                }
            }.apply(runner);
            RunNotifier notifier = new RunNotifier();
            notifier.addListener(new RunListener() {
                @Override
                public void testStarted(Description d) {
                    synchronized (started) {
                        started[0]++;
                    }
                    ran.merge(d, 1, Integer::sum);
                }

                @Override
                public void testIgnored(Description d) {
                    synchronized (started) {
                        started[0]++;
                    }
                }

                @Override
                public void testAssumptionFailure(Failure f) {
                    stopped.merge(f.getDescription(), 1, Integer::sum);
                }

                @Override
                public void testFailure(Failure f) {
                    failedTests.add(f.getDescription());
                    synchronized (failure) {
                        if (failure[0] == null) failure[0] = String.valueOf(f);
                    }
                }
            });
            runner.run(notifier);
        } catch (NoTestsRemainException e) {
            // The first pass already ran everything the class has
        } catch (Throwable t) {
            if (failure[0] == null) failure[0] = String.valueOf(t);
        }
        int passed = 0;
        int aborted = 0;
        synchronized (ran) {
            for (Map.Entry<Description, Integer> e : ran.entrySet()) {
                if (!failedTests.contains(e.getKey())) passed += Math.max(0, e.getValue() - stopped.getOrDefault(e.getKey(), 0));
            }
        }
        synchronized (stopped) {
            for (int n : stopped.values()) aborted += n;
        }
        return new RestOfClass(started[0], passed, aborted, failure[0]);
    }

    /** Every test under {@code d}, mapped to the display and method names of its ancestors. */
    private static void collectTests(Description d, List<String> ancestors, Map<String, Set<String>> out) {
        if (d.isTest()) {
            if (d.getMethodName() != null) {
                out.computeIfAbsent(d.getMethodName(), k -> new HashSet<>()).addAll(ancestors);
            }
            return;
        }
        ancestors.add(d.getDisplayName());
        if (d.getMethodName() != null) ancestors.add(d.getMethodName());
        for (Description child : d.getChildren()) {
            collectTests(child, ancestors, out);
        }
        if (d.getMethodName() != null) ancestors.remove(ancestors.size() - 1);
        ancestors.remove(ancestors.size() - 1);
    }

    /** A few of the names the class does have, so a mismatch can be diagnosed from the log. */
    private static String sample(Set<String> names) {
        if (names.isEmpty()) return "";
        List<String> sorted = new ArrayList<>(names);
        Collections.sort(sorted);
        int shown = Math.min(3, sorted.size());
        return " (it has " + sorted.size() + " test(s), e.g. " + sorted.subList(0, shown) + ")";
    }

    /** What tests that started this often, and stopped on an assumption that often, came to. */
    private static String ranAs(int started, int aborted) {
        if (started == 0) return outcome("skipped", 0);
        if (aborted >= started) return outcome("aborted", started);
        return outcome("passed", started);
    }

    private static String outcome(String kind, int invocations) {
        return kind + "\t" + invocations;
    }

    /** {@code adds(1, 2, 3) [0]} / {@code adds[0]} -> {@code adds}. */
    private static String bareMethodName(String name) {
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '(' || c == '[') return name.substring(0, i);
        }
        return name;
    }
}
