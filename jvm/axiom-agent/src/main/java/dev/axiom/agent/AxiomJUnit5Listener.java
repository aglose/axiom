package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Auto-registered JUnit Platform (JUnit 5) listener via {@code META-INF/services}.
 */
public final class AxiomJUnit5Listener implements TestExecutionListener {

    /** By unique id: invocations of a parameterized test share the id their witness is written under. */
    private final ConcurrentHashMap<String, Long> startNanos = new ConcurrentHashMap<>();
    /** This listener belongs to a launcher that a test started: its tests are part of that test. */
    private volatile boolean nested;

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        // Discovery is over: test code it ran belongs to every test of the plan
        nested = !AxiomProbes.beginPlan();
        if (nested) return;
        if (parallelEnabled(testPlan)) AxiomProbes.markConcurrent();
    }

    /** Whether JUnit Jupiter may run this plan's tests in parallel (its configuration or a system property). */
    static boolean parallelEnabled(TestPlan testPlan) {
        String key = "junit.jupiter.execution.parallel.enabled";
        if (Boolean.parseBoolean(System.getProperty(key))) return true;
        try {
            return testPlan.getConfigurationParameters().getBoolean(key).orElse(false);
        } catch (Throwable older) {
            // TestPlan.getConfigurationParameters() is JUnit Platform 1.8+
            return false;
        }
    }

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        if (!nested) AxiomProbes.endPlan();
    }

    @Override
    public void executionStarted(TestIdentifier id) {
        if (!id.isTest() || nested) return;
        // The Vintage engine passes on what the RunNotifier hook has reported, with the parameters of
        // the test left out of its name: one test, one witness
        if (id.getUniqueId().contains("[engine:junit-vintage]") && AxiomJUnit4Bridge.reportsCurrentTest()) return;
        startNanos.put(id.getUniqueId(), System.nanoTime());
        AxiomProbes.beginTest(canonicalId(id));
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        if (!id.isTest()) return;
        Long start = startNanos.remove(id.getUniqueId());
        if (start == null) return; // not started here, see executionStarted
        long durationUs = Math.max(1L, (System.nanoTime() - start) / 1_000L);
        boolean passed = result.getStatus() == TestExecutionResult.Status.SUCCESSFUL;
        AxiomProbes.endTest(canonicalId(id), passed, durationUs);
    }

    private static String canonicalId(TestIdentifier id) {
        return id.getSource()
                .filter(s -> s instanceof MethodSource)
                .map(s -> (MethodSource) s)
                .map(m -> m.getClassName() + "#" + m.getMethodName())
                .orElse(id.getUniqueId());
    }
}
