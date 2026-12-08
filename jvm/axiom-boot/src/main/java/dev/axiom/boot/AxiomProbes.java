package dev.axiom.boot;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-dependency Bootstrap-ClassLoader bridge loaded via
 * {@code Instrumentation.appendToBootstrapClassLoaderSearch}.
 *
 * <p>Because every JVM ClassLoader (including Robolectric's {@code SandboxClassLoader})
 * delegates bootstrap classes here, instrumented bytecode never hits {@code ClassCastException}
 * across ClassLoader boundaries.
 */
public final class AxiomProbes {

    private static final int INITIAL_CAPACITY = 16_384;
    private static final ConcurrentHashMap<String, Integer> ATOM_TO_ID = new ConcurrentHashMap<>(INITIAL_CAPACITY);
    private static volatile String[] idToAtom = new String[INITIAL_CAPACITY];
    private static final AtomicInteger NEXT_ID = new AtomicInteger(0);
    private static final Object GROW_LOCK = new Object();

    /**
     * Global active probe array for the currently executing test in this worker JVM.
     * Captures hits across spawned coroutine/executor threads with minimal overhead:
     * a single volatile read + L1-cached branch check.
     */
    public static volatile boolean[] activeProbes = new boolean[INITIAL_CAPACITY];

    /** Atoms hit during classloading/fixture init before a test begins (class-level setup). */
    private static volatile boolean[] classFixtureProbes = new boolean[INITIAL_CAPACITY];

    private static volatile boolean testRunning = false;
    private static volatile boolean classFixtureRunning = false;
    private static volatile String currentTestId = null;
    private static final Set<String> activeDynamicAtoms = ConcurrentHashMap.newKeySet();
    private static final Set<String> classFixtureDynamicAtoms = ConcurrentHashMap.newKeySet();
    private static final Set<String> activeTaints = ConcurrentHashMap.newKeySet();
    private static final Set<String> activeStaticWrites = ConcurrentHashMap.newKeySet();
    private static volatile Path outputFile = null;
    private static final Object IO_LOCK = new Object();

    private AxiomProbes() {}

    public static void configureOutput(Path witnessFile) {
        outputFile = witnessFile;
        try {
            if (witnessFile.getParent() != null) {
                Files.createDirectories(witnessFile.getParent());
            }
        } catch (IOException ignored) {
            // Will fail noisily on write if unwritable.
        }
    }

    /** Registers a canonical atom key (e.g. {@code M:com/foo/Bar#baz()V}) and returns a dense integer ID. */
    public static int registerAtom(String atomKey) {
        Integer existing = ATOM_TO_ID.get(atomKey);
        if (existing != null) {
            return existing;
        }
        synchronized (GROW_LOCK) {
            existing = ATOM_TO_ID.get(atomKey);
            if (existing != null) {
                return existing;
            }
            int id = NEXT_ID.getAndIncrement();
            if (id >= idToAtom.length) {
                int newCap = idToAtom.length * 2;
                idToAtom = Arrays.copyOf(idToAtom, newCap);
                activeProbes = Arrays.copyOf(activeProbes, newCap);
                classFixtureProbes = Arrays.copyOf(classFixtureProbes, newCap);
            }
            idToAtom[id] = atomKey;
            ATOM_TO_ID.put(atomKey, id);
            return id;
        }
    }

    /** Ultra-hot sticky probe invoked from instrumented method entries & {@code <clinit>}. */
    public static void hit(int atomId) {
        if (testRunning) {
            boolean[] probes = activeProbes;
            if (atomId >= 0 && atomId < probes.length && !probes[atomId]) {
                probes[atomId] = true;
            }
        } else if (classFixtureRunning) {
            boolean[] probes = classFixtureProbes;
            if (atomId >= 0 && atomId < probes.length && !probes[atomId]) {
                probes[atomId] = true;
            }
        }
    }

    /** Records a hierarchy/vtable dependency ({@code H:<internalName>}) when a class is initialized or instantiated. */
    public static void hitHierarchy(int hierarchyAtomId) {
        hit(hierarchyAtomId);
    }

    /** Records a key-level Android/Compose resource read ({@code R:<module>:<type>:<key>}). */
    public static void recordResourceKey(String atomKey) {
        if (testRunning) {
            activeDynamicAtoms.add(atomKey);
        } else if (classFixtureRunning) {
            classFixtureDynamicAtoms.add(atomKey);
        }
    }

    /** Records a negative lookup witness ({@code N:<kind>:<name>}) when a class/resource/service is absent. */
    public static void recordNegativeLookup(String kind, String name) {
        String key = "N:" + kind + ":" + name;
        if (testRunning) {
            activeDynamicAtoms.add(key);
        } else if (classFixtureRunning) {
            classFixtureDynamicAtoms.add(key);
        }
    }

    /** Marks the active test as unsealed (e.g., unbounded reflection) so RTS never skips it unsoundly. */
    public static void recordTaint(String reason) {
        if (testRunning) {
            activeTaints.add(reason);
        }
    }

    /** Records a write to a non-final static field ({@code PUTSTATIC}) for hermeticity leak detection. */
    public static void recordStaticWrite(String fieldKey) {
        if (testRunning) {
            activeStaticWrites.add(fieldKey);
        }
    }

    /** Records a dynamic lookup ({@code Class.forName}, {@code getResource}, {@code ServiceLoader}) and taints if needed. */
    public static void recordDynamicLookup(String kind, String target) {
        if (target == null || target.isEmpty()) {
            recordTaint("DYNAMIC_" + kind + "_UNKNOWN");
            return;
        }
        String key = "L:" + kind + ":" + target;
        if (testRunning) {
            activeDynamicAtoms.add(key);
        } else if (classFixtureRunning) {
            classFixtureDynamicAtoms.add(key);
        }
    }

    public static void beginTestClass() {
        Arrays.fill(classFixtureProbes, false);
        classFixtureDynamicAtoms.clear();
        classFixtureRunning = true;
    }

    public static void endTestClass() {
        classFixtureRunning = false;
        Arrays.fill(classFixtureProbes, false);
        classFixtureDynamicAtoms.clear();
    }

    public static void beginTest(String testId) {
        currentTestId = testId;
        Arrays.fill(activeProbes, false);
        activeDynamicAtoms.clear();
        activeTaints.clear();
        activeStaticWrites.clear();
        testRunning = true;
    }

    public static List<String> endTest(String testId, boolean passed, long durationUs) {
        testRunning = false;
        int count = NEXT_ID.get();
        boolean[] probes = activeProbes;
        boolean[] fixtureProbes = classFixtureProbes;
        String[] names = idToAtom;

        List<String> atoms = new ArrayList<>();
        int limit = Math.min(count, Math.min(probes.length, Math.min(fixtureProbes.length, names.length)));
        for (int i = 0; i < limit; i++) {
            if (probes[i] || fixtureProbes[i]) {
                String name = names[i];
                if (name != null) {
                    atoms.add(name);
                }
            }
        }
        atoms.addAll(classFixtureDynamicAtoms);
        atoms.addAll(activeDynamicAtoms);
        Collections.sort(atoms);

        List<String> taints = new ArrayList<>(activeTaints);
        Collections.sort(taints);

        List<String> staticWrites = new ArrayList<>(activeStaticWrites);
        Collections.sort(staticWrites);

        String resolvedId = testId != null ? testId : String.valueOf(currentTestId);
        writeWitnessRecord(resolvedId, passed, durationUs, taints, staticWrites, atoms);
        currentTestId = null;
        return atoms;
    }

    private static void writeWitnessRecord(
            String testId,
            boolean passed,
            long durationUs,
            List<String> taints,
            List<String> staticWrites,
            List<String> atoms) {
        Path out = outputFile;
        if (out == null) {
            return;
        }
        StringBuilder sb = new StringBuilder(256 + atoms.size() * 48);
        sb.append("{\"test\":\"").append(escapeJson(testId))
                .append("\",\"passed\":").append(passed)
                .append(",\"duration_us\":").append(durationUs)
                .append(",\"sealed\":").append(taints.isEmpty())
                .append(",\"taints\":[");
        for (int i = 0; i < taints.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(escapeJson(taints.get(i))).append('"');
        }
        sb.append("],\"static_writes\":[");
        for (int i = 0; i < staticWrites.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(escapeJson(staticWrites.get(i))).append('"');
        }
        sb.append("],\"atoms\":[");
        for (int i = 0; i < atoms.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(escapeJson(atoms.get(i))).append('"');
        }
        sb.append("]}\n");

        synchronized (IO_LOCK) {
            try (BufferedWriter w = Files.newBufferedWriter(
                    out,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND)) {
                w.write(sb.toString());
            } catch (IOException e) {
                System.err.println("[axiom] Failed writing witness for " + testId + ": " + e.getMessage());
            }
        }
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
