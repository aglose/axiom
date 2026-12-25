package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.testng.IConfigurationListener;
import org.testng.IExecutionListener;
import org.testng.ITestContext;
import org.testng.ITestListener;
import org.testng.ITestNGMethod;
import org.testng.ITestResult;
import org.testng.xml.XmlClass;

/**
 * Auto-registered TestNG listener via {@code META-INF/services}.
 *
 * <p>Gradle hands TestNG all classes of a test JVM at once, and TestNG mixes their methods, data providers and
 * suite-wide setup as it likes. So the run is recorded as one: each of its classes gets a witness with everything
 * the run did, and the outcome of the run. A class made by another one's {@code @Factory} is then never
 * selected without that factory.
 */
public final class AxiomTestNGListener implements IExecutionListener, ITestListener, IConfigurationListener {

    private final Set<String> classes = Collections.synchronizedSet(new TreeSet<>());
    private volatile boolean recording;
    private volatile boolean passed = true;
    private volatile long start;

    @Override
    public void onExecutionStart() {
        // The JUnit Platform engine for TestNG also starts TestNG to find tests, without running them
        if (runsInJUnitPlatform()) return;
        // A TestNG that a test started belongs to that test
        recording = AxiomProbes.beginPlan();
        if (!recording) return;
        start = System.nanoTime();
        AxiomProbes.beginTest(null);
    }

    private static boolean runsInJUnitPlatform() {
        try {
            Class.forName("org.junit.support.testng.engine.TestNGTestEngine", false, AxiomTestNGListener.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError none) {
            return false;
        }
    }

    @Override
    public void onStart(ITestContext context) {
        if (!recording) return;
        String parallel = String.valueOf(context.getCurrentXmlTest().getParallel());
        if (!parallel.equalsIgnoreCase("none") && !parallel.equalsIgnoreCase("false")) {
            AxiomProbes.markConcurrent();
            AxiomProbes.recordTaint("CONCURRENT_TESTS");
        }
        for (XmlClass c : context.getCurrentXmlTest().getXmlClasses()) add(c.getSupportClass());
        for (ITestNGMethod m : context.getAllTestMethods()) add(m.getTestClass().getRealClass());
    }

    private void add(Class<?> type) {
        if (classes.add(type.getName())) AxiomProbes.recordTestClass(type);
    }

    @Override
    public void onExecutionFinish() {
        if (!recording) return;
        recording = false;
        List<String> ids = List.copyOf(classes);
        long durationUs = Math.max(1L, (System.nanoTime() - start) / 1_000L / Math.max(1, ids.size()));
        // One window, reported once per class: every witness is that of the whole run
        for (int i = 1; i < ids.size(); i++) AxiomProbes.beginTest(ids.get(i));
        for (String id : ids) AxiomProbes.endTest(id, passed, durationUs);
    }

    @Override
    public void onTestFailure(ITestResult result) {
        passed = false;
    }

    /** A dependency that failed, an attempt that is run again, or a {@code SkipException}: no evidence of a pass. */
    @Override
    public void onTestSkipped(ITestResult result) {
        passed = false;
    }

    @Override
    public void onTestFailedButWithinSuccessPercentage(ITestResult result) {
        passed = false;
    }

    @Override
    public void onConfigurationFailure(ITestResult result) {
        passed = false;
    }

    @Override
    public void onConfigurationSkip(ITestResult result) {
        passed = false;
    }

    // Older TestNG versions have no default methods for these
    @Override public void onTestStart(ITestResult result) {}
    @Override public void onTestSuccess(ITestResult result) {}
    @Override public void onFinish(ITestContext context) {}
    @Override public void onConfigurationSuccess(ITestResult result) {}
}
