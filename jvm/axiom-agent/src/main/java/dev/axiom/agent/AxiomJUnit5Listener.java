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

    private final ConcurrentHashMap<String, Long> startNanos = new ConcurrentHashMap<>();

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        // Discovery is over: test code it ran belongs to every test of the plan
        AxiomProbes.beginPlan();
    }

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        AxiomProbes.endPlan();
    }

    @Override
    public void executionStarted(TestIdentifier id) {
        if (!id.isTest()) return;
        String key = canonicalId(id);
        startNanos.put(key, System.nanoTime());
        AxiomProbes.beginTest(key);
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        if (!id.isTest()) return;
        String key = canonicalId(id);
        Long start = startNanos.remove(key);
        long durationUs = start != null ? Math.max(1L, (System.nanoTime() - start) / 1_000L) : 0L;
        boolean passed = result.getStatus() == TestExecutionResult.Status.SUCCESSFUL;
        AxiomProbes.endTest(key, passed, durationUs);
    }

    private static String canonicalId(TestIdentifier id) {
        return id.getSource()
                .filter(s -> s instanceof MethodSource)
                .map(s -> (MethodSource) s)
                .map(m -> m.getClassName() + "#" + m.getMethodName())
                .orElse(id.getUniqueId());
    }
}
