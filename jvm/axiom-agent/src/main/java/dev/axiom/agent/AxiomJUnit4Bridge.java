package dev.axiom.agent;

import dev.axiom.boot.AxiomProbes;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reflection-safe bridge invoked by bytecode injected into JUnit 4's {@code RunNotifier}.
 * Takes {@code Object} so it works across any JUnit 4 classloader without hard link dependencies.
 */
public final class AxiomJUnit4Bridge {

    private static final ConcurrentHashMap<String, Long> START_NANOS = new ConcurrentHashMap<>();
    private static final Set<String> FAILED_TESTS = ConcurrentHashMap.newKeySet();

    private AxiomJUnit4Bridge() {}

    public static void onTestStarted(Object description) {
        String id = describe(description);
        if (id == null) return;
        FAILED_TESTS.remove(id);
        START_NANOS.put(id, System.nanoTime());
        AxiomProbes.beginTest(id);
    }

    public static void onTestFailure(Object failure) {
        if (failure == null) return;
        try {
            Method getDesc = failure.getClass().getMethod("getDescription");
            String id = describe(getDesc.invoke(failure));
            if (id != null) {
                FAILED_TESTS.add(id);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void onTestFinished(Object description) {
        String id = describe(description);
        if (id == null) return;
        Long start = START_NANOS.remove(id);
        long durationUs = start != null ? Math.max(1L, (System.nanoTime() - start) / 1_000L) : 0L;
        boolean passed = !FAILED_TESTS.remove(id);
        AxiomProbes.endTest(id, passed, durationUs);
    }

    private static String describe(Object description) {
        if (description == null) return null;
        try {
            Method getClassName = description.getClass().getMethod("getClassName");
            Method getMethodName = description.getClass().getMethod("getMethodName");
            String cls = (String) getClassName.invoke(description);
            String mtd = (String) getMethodName.invoke(description);
            if (cls == null || mtd == null) {
                return null;
            }
            return cls + "#" + mtd;
        } catch (Throwable t) {
            return null;
        }
    }
}
