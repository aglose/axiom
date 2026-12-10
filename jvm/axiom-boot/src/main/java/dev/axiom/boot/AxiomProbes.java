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
    private static final Set<String> activeLookups = ConcurrentHashMap.newKeySet();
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

    // ---- Exact lookups -------------------------------------------------------------------
    //
    // A test that loads a class by name, opens a classpath resource, reads a file or loads a
    // service used to be tainted outright: it ran on every PR for ever. The calls below record
    // WHAT was looked up instead. `axiom snapshot` turns each lookup into an atom that is
    // re-hashed at select time (H:<class>, RES:<resource name>, FILE:<repo path>, SVC:<service>),
    // and only keeps the test unsealed when a lookup cannot be tracked (see
    // dev.axiom.hash.DynamicAtoms). Anything these probes cannot
    // capture falls back to recordTaint, so the default stays "never skip".
    //
    // One lookup is `kind|target|urls|site`, each field percent-encoded by encodeField.

    /** {@code Class.forName(name)}: the test depends on that class existing with its current shape. */
    public static void recordClassLookup(String name, String site) {
        if (!testRunning) return;
        if (name == null || name.isEmpty()) {
            activeTaints.add("REFLECTION_CLASS_FOR_NAME:" + site);
            return;
        }
        addLookup("CLASS", name, "", site);
    }

    /**
     * {@code Class/ClassLoader.getResource*(name)}; {@code receiver} is the {@code Class} or
     * {@code ClassLoader} the call was made on, or null for {@code ClassLoader.getSystemResource*}.
     * A resource that is not found stays a taint: there is no file whose appearance could be watched.
     */
    public static void recordResourceLookup(Object receiver, String name, boolean all, String site) {
        if (!testRunning) return;
        try {
            if (name == null) {
                activeTaints.add("CLASSPATH_RESOURCE_LOOKUP:" + site);
                return;
            }
            String absolute = name;
            StringBuilder urls = new StringBuilder();
            if (receiver instanceof Class<?>) {
                Class<?> c = (Class<?>) receiver;
                if (name.startsWith("/")) {
                    absolute = name.substring(1);
                } else {
                    String cn = c.getName();
                    int dot = cn.lastIndexOf('.');
                    absolute = dot < 0 ? name : cn.substring(0, dot).replace('.', '/') + "/" + name;
                }
                java.net.URL u = c.getResource(name);
                if (u != null) urls.append(u);
            } else {
                ClassLoader loader = receiver instanceof ClassLoader
                        ? (ClassLoader) receiver : ClassLoader.getSystemClassLoader();
                if (all) {
                    java.util.Enumeration<java.net.URL> found = loader.getResources(name);
                    while (found.hasMoreElements()) {
                        if (urls.length() > 0) urls.append(' ');
                        urls.append(found.nextElement());
                    }
                } else {
                    java.net.URL u = loader.getResource(name);
                    if (u != null) urls.append(u);
                }
            }
            if (urls.length() == 0) {
                activeTaints.add("CLASSPATH_RESOURCE_LOOKUP:" + site);
                return;
            }
            addLookup("RES", absolute, urls.toString(), site);
        } catch (Throwable t) {
            activeTaints.add("CLASSPATH_RESOURCE_LOOKUP:" + site);
        }
    }

    /**
     * A file read; {@code pathLike} is the {@code String}, {@code File} or {@code Path} handed to
     * the read call. Files under {@code java.io.tmpdir} are scratch files the test (or its
     * fixtures) wrote and are not a dependency.
     */
    public static void recordFileRead(Object pathLike, String site) {
        if (!testRunning) return;
        try {
            java.io.File file;
            if (pathLike instanceof String) {
                file = new java.io.File((String) pathLike);
            } else if (pathLike instanceof java.io.File) {
                file = (java.io.File) pathLike;
            } else if (pathLike instanceof Path && ((Path) pathLike).getFileSystem() == java.nio.file.FileSystems.getDefault()) {
                file = ((Path) pathLike).toFile();
            } else {
                // FileDescriptor, a zip/in-memory file system, null: not something to hash later
                activeTaints.add("FILESYSTEM_READ:" + site);
                return;
            }
            Path abs = file.toPath().toAbsolutePath().normalize();
            String tmp = System.getProperty("java.io.tmpdir");
            if (tmp != null && !tmp.isEmpty() && abs.startsWith(Path.of(tmp).toAbsolutePath().normalize())) {
                return;
            }
            addLookup("FILE", abs.toString(), "", site);
        } catch (Throwable t) {
            activeTaints.add("FILESYSTEM_READ:" + site);
        }
    }

    /** {@code ServiceLoader.load(service)}: providers come from the thread's context class loader. */
    public static void recordServiceLookup(Class<?> service, String site) {
        if (!testRunning) return;
        ClassLoader context = null;
        try {
            context = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {
            // falls back to the system class loader, as ServiceLoader does
        }
        recordServiceLookup(service, context, site);
    }

    /**
     * {@code ServiceLoader.load(service, loader)}: the test depends on every
     * {@code META-INF/services/<service>} file that loader can see. Which ones those are is
     * recorded; finding none is recorded too (a provider may be registered later). The provider
     * classes themselves leave their own {@code M:}/{@code H:} atoms when they are instantiated.
     */
    public static void recordServiceLookup(Class<?> service, ClassLoader loader, String site) {
        if (!testRunning) return;
        try {
            if (service == null) {
                activeTaints.add("REFLECTION_SERVICE_LOADER:" + site);
                return;
            }
            ClassLoader cl = loader != null ? loader : ClassLoader.getSystemClassLoader();
            java.util.Enumeration<java.net.URL> found = cl.getResources("META-INF/services/" + service.getName());
            // A child-first loader (Robolectric's sandbox) reports the same file twice
            java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<>();
            while (found.hasMoreElements()) {
                urls.add(found.nextElement().toString());
            }
            addLookup("SVC", service.getName(), String.join(" ", urls), site);
        } catch (Throwable t) {
            activeTaints.add("REFLECTION_SERVICE_LOADER:" + site);
        }
    }

    private static void addLookup(String kind, String target, String urls, String site) {
        activeLookups.add(kind + "|" + encodeField(target) + "|" + encodeField(urls) + "|" + encodeField(site));
    }

    /**
     * Percent-encodes the characters that separate fields in witness lines and golden stores
     * ({@code | , " \}, control characters) and {@code %} itself, so names and paths survive.
     */
    public static String encodeField(String s) {
        StringBuilder out = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean special = c < 0x20 || c == '%' || c == '|' || c == ',' || c == '"' || c == '\\';
            if (special && out == null) {
                out = new StringBuilder(s.length() + 8).append(s, 0, i);
            }
            if (out != null) {
                if (special) {
                    out.append('%').append(Character.forDigit((c >> 4) & 0xF, 16)).append(Character.forDigit(c & 0xF, 16));
                } else {
                    out.append(c);
                }
            }
        }
        return out == null ? s : out.toString();
    }

    /** Inverse of {@link #encodeField}. */
    public static String decodeField(String s) {
        if (s.indexOf('%') < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()
                    && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                out.append((char) (Character.digit(s.charAt(i + 1), 16) * 16 + Character.digit(s.charAt(i + 2), 16)));
                i += 2;
            } else {
                out.append(c);
            }
        }
        return out.toString();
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
        activeLookups.clear();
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

        List<String> lookups = new ArrayList<>(activeLookups);
        Collections.sort(lookups);

        String resolvedId = testId != null ? testId : String.valueOf(currentTestId);
        writeWitnessRecord(resolvedId, passed, durationUs, taints, staticWrites, lookups, atoms);
        currentTestId = null;
        return atoms;
    }

    private static void writeWitnessRecord(
            String testId,
            boolean passed,
            long durationUs,
            List<String> taints,
            List<String> staticWrites,
            List<String> lookups,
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
        // "sealed" still means "no taints"; lookups are settled by `axiom snapshot`
        sb.append("],\"lookups\":[");
        for (int i = 0; i < lookups.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(lookups.get(i)).append('"');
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
