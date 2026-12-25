package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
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
    /** The Spock and Kotest specs that are running, by the unique id of their container. */
    private final ConcurrentHashMap<String, Spec> specs = new ConcurrentHashMap<>();
    private volatile Thread planThread;
    /** This listener belongs to a launcher that a test started: its tests are part of that test. */
    private volatile boolean nested;

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        // Discovery is over: test code it ran belongs to every test of the plan
        nested = !AxiomProbes.beginPlan();
        if (nested) return;
        planThread = Thread.currentThread();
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
        if (nested) return;
        String spec = specOf(id.getUniqueId());
        if (spec != null) {
            if (spec.equals(id.getUniqueId())) startSpec(id);
            return;
        }
        if (!id.isTest()) return;
        // The Vintage engine passes on what the RunNotifier hook has reported, with the parameters of
        // the test left out of its name: one test, one witness
        if (id.getUniqueId().contains("[engine:junit-vintage]") && AxiomJUnit4Bridge.reportsCurrentTest()) return;
        startNanos.put(id.getUniqueId(), System.nanoTime());
        AxiomProbes.beginTest(canonicalId(id));
    }

    @Override
    public void executionSkipped(TestIdentifier id, String reason) {
        String spec = specOf(id.getUniqueId());
        Spec running = spec == null ? null : specs.get(spec);
        if (running != null) running.skipped = true;
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
        String spec = specOf(id.getUniqueId());
        if (spec != null) {
            Spec running = specs.get(spec);
            if (running == null) return;
            if (result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) running.passed = false;
            if (!spec.equals(id.getUniqueId())) return;
            AxiomProbes.endTest(running.className, running.passed, Math.max(1L, (System.nanoTime() - running.start) / 1_000L),
                    running.skipped ? "SKIPPED_TESTS" : null);
            specs.remove(spec);
            return;
        }
        if (!id.isTest()) return;
        Long start = startNanos.remove(id.getUniqueId());
        if (start == null) return; // not started here, see executionStarted
        long durationUs = Math.max(1L, (System.nanoTime() - start) / 1_000L);
        boolean passed = result.getStatus() == TestExecutionResult.Status.SUCCESSFUL;
        AxiomProbes.endTest(canonicalId(id), passed, durationUs);
    }

    /** One Spock or Kotest spec: its witness covers all its cases, setup and teardown. */
    private static final class Spec {
        final String className;
        final long start = System.nanoTime();
        volatile boolean passed = true;
        /** What decides to skip a case may be outside the recorded code: the system, a tag, a condition. */
        volatile boolean skipped;

        Spec(String className) {
            this.className = className;
        }
    }

    /**
     * The unique id of the spec a Spock or Kotest test belongs to, or null for other engines. These have one
     * witness per spec, because names of cases are generated from data or move when a case is added above.
     */
    static String specOf(String uniqueId) {
        if (!uniqueId.startsWith("[engine:spock]/[spec:") && !uniqueId.startsWith("[engine:kotest]/[spec:")) return null;
        int end = uniqueId.indexOf("]/", uniqueId.indexOf("/[spec:"));
        return end < 0 ? uniqueId : uniqueId.substring(0, end + 1);
    }

    private void startSpec(TestIdentifier id) {
        ClassSource source = id.getSource().filter(s -> s instanceof ClassSource).map(s -> (ClassSource) s).orElse(null);
        // Without its class there is no name to select it by. Gradle's results then have no witness: a refused capture.
        if (source == null) return;
        Spec spec = new Spec(source.getClassName());
        specs.put(id.getUniqueId(), spec);
        // A pool runs the specs: what one constructs can fall between two others. Kotest reports specs that
        // overlapped one after the other, so only a witness with all that ran before holds what they did
        if (Thread.currentThread() != planThread || !AxiomProbes.isCumulative() && id.getUniqueId().startsWith("[engine:kotest]")) {
            AxiomProbes.markConcurrent();
        }
        AxiomProbes.beginTest(spec.className);
        if (specs.size() > 1) {
            AxiomProbes.markConcurrent();
            AxiomProbes.recordTaint("CONCURRENT_TESTS");
        }
        try {
            AxiomProbes.recordTestClass(source.getJavaClass());
        } catch (Throwable unreadable) {
            AxiomProbes.recordTaint("TEST_CLASS_NOT_READ");
        }
    }

    private static String canonicalId(TestIdentifier id) {
        return id.getSource()
                .filter(s -> s instanceof MethodSource)
                .map(s -> (MethodSource) s)
                .map(m -> m.getClassName() + "#" + m.getMethodName())
                .orElse(id.getUniqueId());
    }
}
