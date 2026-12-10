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
     * @param methodNames requested tests, exactly as {@code Description.getMethodName()} names them
     * @return one entry per requested name: {@code null} if it passed (or was skipped by
     *     {@code @Ignore} / an assumption), otherwise the failure text
     */
    public static String[] run(Class<?> testClass, String[] methodNames) {
        final Set<String> wanted = new HashSet<>();
        // Names the filter lets through. JUnitParams offers `adds` to the filter and only later
        // expands it to `adds(1, 2, 3) [0]`, so the bare method name must pass too. Tests that
        // run without having been requested are simply not reported.
        final Set<String> accept = new HashSet<>();
        for (String n : methodNames) {
            wanted.add(n);
            accept.add(n);
            accept.add(bareMethodName(n));
        }

        final Map<String, String> failed = Collections.synchronizedMap(new HashMap<>());
        final Set<String> seen = Collections.synchronizedSet(new HashSet<>());
        final List<String> classLevelFailures = Collections.synchronizedList(new ArrayList<>());
        final boolean[] classSkipped = {false};

        Runner runner = Request.aClass(testClass).getRunner();
        boolean anyMatch = true;
        try {
            new Filter() {
                @Override
                public boolean shouldRun(Description d) {
                    if (d.isTest()) {
                        return accept.contains(d.getMethodName());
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

        if (anyMatch) {
            RunNotifier notifier = new RunNotifier();
            notifier.addListener(new RunListener() {
                @Override
                public void testStarted(Description d) {
                    if (d.getMethodName() != null) seen.add(d.getMethodName());
                }

                @Override
                public void testIgnored(Description d) {
                    if (d.getMethodName() != null) seen.add(d.getMethodName());
                    else classSkipped[0] = true;
                }

                @Override
                public void testAssumptionFailure(Failure f) {
                    String name = f.getDescription().getMethodName();
                    if (name != null) seen.add(name);
                    else classSkipped[0] = true;
                }

                @Override
                public void testFailure(Failure f) {
                    String name = f.getDescription().getMethodName();
                    if (name != null && wanted.contains(name)) {
                        failed.putIfAbsent(name, String.valueOf(f));
                    } else if (name == null || "initializationError".equals(name)) {
                        // @BeforeClass / @AfterClass / @ClassRule, or the runner could not be built
                        classLevelFailures.add(String.valueOf(f));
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
        for (int i = 0; i < methodNames.length; i++) {
            String n = methodNames[i];
            String failure = failed.get(n);
            if (failure != null) {
                out[i] = failure;
            } else if (!classLevelFailures.isEmpty()) {
                out[i] = classLevelFailures.get(0);
            } else if (!seen.contains(n) && !classSkipped[0]) {
                // Fail closed: a requested test that never started did not pass
                out[i] = "No tests found matching " + n + " in " + testClass.getName();
            }
        }
        return out;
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
