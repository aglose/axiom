package dev.axiom.boot;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-dependency Bootstrap-ClassLoader bridge loaded via
 * {@code Instrumentation.appendToBootstrapClassLoaderSearch}.
 *
 * <p>Because every JVM ClassLoader (including Robolectric's {@code SandboxClassLoader})
 * delegates bootstrap classes here, instrumented bytecode never hits {@code ClassCastException}
 * across ClassLoader boundaries.
 *
 * <h2>What a test's witness holds</h2>
 *
 * A test depends on the code that ran while it ran, and on the code that computed every value
 * it read. The second part is what a JVM shared by many tests hides: a value computed once is
 * read by every later test without its code running again. So a witness is the union of
 * <ol>
 *   <li>what ran between {@link #beginTest} and {@link #endTest};</li>
 *   <li>what ran <em>outside</em> any test since the previous class finished: the constructor and
 *       field initializers of the test instance, {@code @BeforeAll} / {@code @BeforeClass},
 *       class rules, parameter providers. Every test of the class gets it;</li>
 *   <li>for each class the test touched, what that class's static initializer ran
 *       ({@link #enterInit} / {@link #exitInit}), whenever and in whichever test that was;</li>
 *   <li>for each {@code kotlin.Lazy} it read that was initialized earlier, what the initializer
 *       ran ({@link #lazyRead} / {@link #lazyDone});</li>
 *   <li>for each static field it read that an earlier test (or fixture) wrote outside a static
 *       initializer, the whole witness of that writer ({@link #staticWrite}).</li>
 * </ol>
 * Where one of these cannot be established (an initializer still running when the test ended,
 * tests overlapping in one JVM) the test is tainted and therefore never skipped.
 *
 * <h2>Cumulative witnesses</h2>
 *
 * The list above follows state kept in static fields, class initializers and {@code kotlin.Lazy}.
 * State kept anywhere else (an entry an earlier test put in a map a singleton holds, a cache
 * inside a library, a system property, a field set through reflection) is not followed. With
 * {@link #setCumulative} each witness also holds everything that ran earlier in the JVM, in
 * tests and outside them. That is a dependency on every value the JVM can hold, however it is
 * held, and it is what {@code -Daxiom.isolation=class} records: the build forks one JVM per test
 * class, so "earlier in the JVM" is the class's own fixtures and earlier tests.
 */
public final class AxiomProbes {

    /**
     * Recorder capability schema version emitted in JSONL witnesses ({@code "rec_v"}).
     * Version 2 guarantees instrumentation for {@code ClassLoader.loadClass}, {@code Lookup.findClass},
     * {@code ClassLoader.resources}, method-reference lookup handles, archive enumeration taints,
     * and array descriptor normalization in {@code Class.forName}.
     */
    public static final int RECORDER_CAPABILITY_VERSION = 2;

    private static final int INITIAL_CAPACITY = 16_384;
    private static final boolean[] NO_PROBES = new boolean[0];

    /** Guards registry growth, phases, captures and everything derived from them. Never held while test code runs. */
    private static final Object LOCK = new Object();

    // ---- Atom registry ------------------------------------------------------------------

    private static final ConcurrentHashMap<String, Integer> ATOM_TO_ID = new ConcurrentHashMap<>(INITIAL_CAPACITY);
    private static volatile String[] idToAtom = new String[INITIAL_CAPACITY];
    /** By atom id; null for the atoms that are nothing more than a name (nearly all of them). */
    private static volatile Meta[] meta = new Meta[INITIAL_CAPACITY];
    private static final AtomicInteger NEXT_ID = new AtomicInteger(0);

    private static final class Meta {
        /** A static field ({@code SR:<class>#<field>}): never written to a witness, it stands for its class. */
        boolean staticField;
        /** Static field: the id of {@code H:<class>}, or -1 when that class is not instrumented. */
        int owner = -1;
        /** Static field: who last wrote it outside a static initializer; null if nobody did. */
        volatile Phase writer;
        /** Class: the ids of {@code H:<superclass>} and {@code H:<interface>}; null if none is instrumented. */
        int[] supers;
        /** Class: what its static initializer ran; one entry per time it ran (once per class loader). */
        Closure init;
        /** Class: {@code R:} atoms of the resource files its code read; null if none (see {@link #recordResourceFile}). */
        volatile Set<String> files;
    }

    // ---- Where hits go -------------------------------------------------------------------

    /**
     * The probe array of whatever is running: a test, the stretch between two tests, or
     * {@link #NO_PROBES} while an initializer is being captured (which sends every hit to
     * {@link #slowHit}). Hits from threads the test spawned land here too.
     */
    private static volatile boolean[] sink;
    /** Where taints, lookups and resource keys go: the innermost capture, else the phase. */
    private static volatile Scope current;
    /** Advances whenever {@link #current} changes and whenever a lazy value has been computed. */
    private static volatile int clock;

    private static volatile Phase phase;
    private static boolean[] testBits = new boolean[INITIAL_CAPACITY];
    private static boolean[] gapBits = new boolean[INITIAL_CAPACITY];
    /**
     * What {@link #endTest} read of {@link #testBits}. A thread that read {@link #sink} before the
     * test ended can still set a hit after that: the next {@link #beginTest} hands it to the gap.
     */
    private static boolean[] scannedBits = new boolean[INITIAL_CAPACITY];
    /** Scratch for {@link Expansion}: all false between two expansions. */
    private static boolean[] marks = new boolean[INITIAL_CAPACITY];

    /** What ran outside tests since the current test class started. */
    private static final Shared fixture = new Shared();
    /** What ran before the current JUnit Platform test plan started executing (discovery). */
    private static final Shared plan = new Shared();
    private static String fixtureClass;

    /** Every witness also holds what ran before it in this JVM (see {@link #setCumulative}). */
    private static volatile boolean cumulative;
    /**
     * A test plan of this JVM may run classes in parallel. Without cumulative witnesses one class's
     * fixtures can then run inside another class's test, or be dropped at a class switch, even
     * where no two tests overlap: every witness is tainted.
     */
    private static volatile boolean concurrentPlan;

    /** Starts not yet matched by a finish; more than one when a test is reported twice, or tests overlap. */
    private static volatile int openTests;
    /** The {@code H:} ids given to {@link #classLoaded}. Never cleared: a class stays loaded. */
    private static int[] loadedClasses = new int[1024];
    private static int loadedCount;
    private static final int BY_OWN_CODE = -1;
    private static final int BY_DISCOVERY_CODE = -2;
    private static volatile boolean recordLoads = true;
    /** The clock of the test that loaded each of them; if none ran, 0 or one of the constants above. */
    private static int[] loadedIn = new int[1024];
    /** Without cumulative witnesses: where the loads of the current test class's fixtures start. */
    private static int fixtureLoads;

    private static Capture[] captures = new Capture[8];
    private static int depth;
    private static int nextToken;

    /** Every lazy whose initializer was seen running, by identity ({@code kotlin.Lazy} does not override equals). */
    private static final WeakHashMap<Object, LazyInfo> LAZIES = new WeakHashMap<>();
    private static volatile Seen[] lazySites = new Seen[256];
    private static final AtomicInteger NEXT_LAZY_SITE = new AtomicInteger(0);

    private static volatile Path outputFile = null;
    private static volatile String taskDir = null;
    private static volatile int captureVersion;

    /** Set by the transformer, so an old agent paired with a new boot jar cannot upgrade a capture. */
    public static void configureCaptureVersion(int version) {
        captureVersion = version;
    }

    private static volatile String taskName = null;
    /** Active recorder capability version registered by the running agent (0 if unregistered/legacy). */
    private static volatile int recorderCapabilityVersion = 0;
    // Process-wide and intentionally sticky across tests and recorder resets.
    private static volatile boolean observingArchUnit;
    private static volatile boolean loadedArchUnit;

    public static void enableArchUnitObservation() {
        observingArchUnit = true;
    }

    public static void archUnitLoaded() {
        loadedArchUnit = true;
    }
    private static final Object IO_LOCK = new Object();

    /** Suffix of the file next to a witness file that lists {@link #externalJar} paths, one per line. */
    public static final String EXTERNAL_JARS_SUFFIX = ".extjars";
    /** Set when classes of downloaded artifacts get no {@code M:}/{@code H:} probes ({@code "ext":true}). */
    private static volatile boolean externalUnprobed;
    private static boolean jarsListed;
    private static final Set<String> EXTERNAL_JARS = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> NEW_EXTERNAL_JARS =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /**
     * Suffix of the file next to a witness file that lists which classes of the repository each JVM loaded, for whatever
     * reason. {@code S <jvm>} when it starts, {@code C <jvm> <class>} for each class and {@code E <jvm> <count>} when it
     * ends. A JVM without its last line was killed, and nothing says what it loaded.
     */
    public static final String LOADED_CLASSES_SUFFIX = ".loads";
    private static final Set<String> SEEN_CLASSES = ConcurrentHashMap.newKeySet();
    /** Names this JVM in its witnesses and in the list; null when there is no list. */
    private static volatile String jvmId;

    /** Starts the list of loaded classes of this JVM. Only for an agent that sees every class. */
    public static void listLoadedClasses() {
        Path out = outputFile;
        if (out == null || jvmId != null) return;
        String id = ProcessHandle.current().pid() + "-" + Long.toHexString(System.currentTimeMillis())
                + "-" + Long.toHexString(System.nanoTime());
        Path list = Path.of(out + LOADED_CLASSES_SUFFIX);
        try {
            append(list, "S\t" + id + "\n");
            // Also what loads after the last test, such as in its teardown
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                String[] classes = SEEN_CLASSES.toArray(new String[0]);
                Arrays.sort(classes);
                StringBuilder text = new StringBuilder(classes.length * 64);
                for (String c : classes) text.append("C\t").append(id).append('\t').append(encodeField(c)).append('\n');
                text.append("E\t").append(id).append('\t').append(classes.length).append('\n');
                try {
                    append(list, text.toString());
                } catch (IOException e) {
                    System.err.println("[axiom] Failed writing " + list + ": " + e.getMessage());
                }
            }, "axiom-loaded-classes"));
            jvmId = id;
        } catch (IOException | IllegalStateException e) {
            System.err.println("[axiom] Failed writing " + list + ": " + e.getMessage());
        }
    }

    /** A class that may be the repository's was loaded, in or outside a test, by any class loader. */
    public static void classSeen(String internalName) {
        SEEN_CLASSES.add(internalName);
    }

    /**
     * Witnesses no longer list the methods of downloaded artifacts that ran. {@code axiom snapshot
     * --manifest} makes up for that with the content of every such jar in {@code TASK:}.
     */
    public static void externalCodeUnprobed() {
        externalUnprobed = true;
    }

    /**
     * A jar of a cache that may also hold build outputs of the repository (Gradle's artifact
     * transforms), whose classes got no probes: a snapshot without a manifest must look into it.
     */
    public static void externalJar(String path) {
        if (EXTERNAL_JARS.add(path)) NEW_EXTERNAL_JARS.add(path);
    }

    private static void append(Path file, String text) throws IOException {
        append(file, text, false);
    }

    /** @param once leave a file that has content as it is: JVMs of one task can write it at the same time */
    private static void append(Path file, String text, boolean once) throws IOException {
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
                java.nio.channels.FileLock ignoredLock = ch.lock()) {
            if (once && ch.size() > 0) return;
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) ch.write(buf);
        }
    }

    static {
        phase = new Phase(null, gapBits);
        current = phase;
        sink = gapBits;
    }

    private AxiomProbes() {}

    /** Taints, lookups and the like: what a stretch of execution depends on besides its probe hits. */
    private static final class Extras {
        final Set<String> dynamicAtoms = ConcurrentHashMap.newKeySet();
        final Set<String> taints = ConcurrentHashMap.newKeySet();
        final Set<String> lookups = ConcurrentHashMap.newKeySet();
        /** Earlier phases whose state was read through a static field. */
        final Set<Phase> carried = ConcurrentHashMap.newKeySet();
        /** Lazies read that had been initialized before this stretch began. */
        final Set<LazyInfo> lazyDeps = ConcurrentHashMap.newKeySet();

        void addAll(Extras o) {
            dynamicAtoms.addAll(o.dynamicAtoms);
            taints.addAll(o.taints);
            lookups.addAll(o.lookups);
            carried.addAll(o.carried);
            lazyDeps.addAll(o.lazyDeps);
        }
    }

    private static class Scope {
        int startClock;
        private volatile Extras extras;

        /** Most scopes (nearly every class initializer) never need one. */
        final Extras extras() {
            Extras e = extras;
            if (e == null) {
                synchronized (this) {
                    e = extras;
                    if (e == null) extras = e = new Extras();
                }
            }
            return e;
        }

        final Extras extrasOrNull() {
            return extras;
        }

        final void absorb(Extras o) {
            if (o != null) extras().addAll(o);
        }

        final void dropExtras() {
            extras = null;
        }
    }

    /** A test, or the stretch between two tests. */
    private static final class Phase extends Scope {
        /** Null between tests. */
        final String testId;
        boolean[] bits;
        /** Arrays replaced when the registry grew; threads that still held them may have written since. */
        List<boolean[]> retired;
        boolean wroteStatics;
        /** Between tests: how many classes were loaded before. */
        int loadsBefore;
        /** Another thread started a test meanwhile: several invocations of one test can have the same id. */
        boolean overlapped;
        final Set<String> staticWrites = ConcurrentHashMap.newKeySet();
        /** The thread that reported the start of the test. */
        final Thread thread = Thread.currentThread();
        /** Test ids a witness line was written for (a test can be reported under two). */
        final Set<String> written = new HashSet<>();
        /** Once it is over: what a later reader of its static state inherits. */
        volatile Result result;

        Phase(String testId, boolean[] bits) {
            this.testId = testId;
            this.bits = bits;
        }
    }

    /** Probe hits kept across several phases. */
    private static final class Shared extends Scope {
        boolean[] bits = new boolean[INITIAL_CAPACITY];
        boolean any;

        void clear() {
            if (any) Arrays.fill(bits, false);
            any = false;
            dropExtras();
        }
    }

    /** A static initializer or a lazy initializer while it runs. */
    private static final class Capture extends Scope {
        /** Static initializer: the id of {@code H:<class>}; -1 for a lazy. */
        final int classId;
        final Object lazy;
        final int token;
        final Thread thread = Thread.currentThread();
        final IntSet ids = new IntSet();

        Capture(int classId, Object lazy, int token) {
            this.classId = classId;
            this.lazy = lazy;
            this.token = token;
        }
    }

    /** What an initializer ran. Immutable once built, apart from {@link #next}. */
    private static final class Closure {
        final int[] ids;
        final Extras extras;
        /** Its end was not seen (it threw, or was still running when a test ended): readers cannot be sealed. */
        final boolean incomplete;
        final String label;
        Closure next;

        Closure(int[] ids, Extras extras, boolean incomplete, String label) {
            this.ids = ids;
            this.extras = extras;
            this.incomplete = incomplete;
            this.label = label;
        }
    }

    private static final class LazyInfo {
        final Closure closure;
        /**
         * When its initializer started. A scope that began after that did not see all of it run
         * (hits go to the innermost capture of any thread), so for that scope it is a dependency.
         */
        final int startClock;

        LazyInfo(Closure closure, int startClock) {
            this.closure = closure;
            this.startClock = startClock;
        }
    }

    /** The lazy last read at a call site, and the clock at that read. */
    private static final class Seen extends WeakReference<Object> {
        final int clock;

        Seen(Object lazy, int clock) {
            super(lazy);
            this.clock = clock;
        }
    }

    private static final class Result {
        final String[] atoms;
        final String[] taints;
        final String[] lookups;

        Result(String[] atoms, String[] taints, String[] lookups) {
            this.atoms = atoms;
            this.taints = taints;
            this.lookups = lookups;
        }
    }

    /** Open-addressing set of atom ids (stored as id + 1; 0 is an empty slot). */
    private static final class IntSet {
        private int[] table = new int[16];
        private int size;

        boolean add(int id) {
            int key = id + 1;
            int mask = table.length - 1;
            int i = (id * 0x9E3779B9) >>> 7 & mask;
            while (table[i] != 0) {
                if (table[i] == key) return false;
                i = (i + 1) & mask;
            }
            table[i] = key;
            if (++size * 2 > table.length) {
                int[] old = table;
                table = new int[old.length * 2];
                size = 0;
                for (int k : old) {
                    if (k != 0) add(k - 1);
                }
            }
            return true;
        }

        boolean contains(int id) {
            int key = id + 1;
            int mask = table.length - 1;
            int i = (id * 0x9E3779B9) >>> 7 & mask;
            while (table[i] != 0) {
                if (table[i] == key) return true;
                i = (i + 1) & mask;
            }
            return false;
        }

        int[] toSortedArray() {
            int[] out = new int[size];
            int n = 0;
            for (int k : table) {
                if (k != 0) out[n++] = k - 1;
            }
            Arrays.sort(out);
            return out;
        }
    }

    /** Classes that run without probes because adding them failed. Never cleared: they stay loaded. */
    private static final Set<String> FAILED_TRANSFORMS = ConcurrentHashMap.newKeySet();

    /**
     * What {@code className} does from now on is not recorded, so neither the open test nor any later
     * one of this JVM can be sealed. Tests that finished before it was loaded did not use it.
     */
    public static void transformFailed(String className, String reason) {
        FAILED_TRANSFORMS.add("TRANSFORM_FAILED:" + className + " (" + reason + ")");
    }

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

    /** Registers the capability version of the active agent transformer (0 disables narrowing capability). */
    public static void configureRecorderCapability(int version) {
        recorderCapabilityVersion = Math.max(0, version);
    }

    /** Records which Gradle test task this JVM is running for exact task-environment attribution. */
    public static void configureTask(String moduleDir, String gradleTaskName) {
        taskDir = (moduleDir != null && !moduleDir.isBlank()) ? moduleDir : null;
        taskName = (gradleTaskName != null && !gradleTaskName.isBlank()) ? gradleTaskName : null;
    }

    /**
     * Forgets everything recorded so far (open tests, fixtures, initializers, lazies, static
     * writers) but keeps the registered atoms, whose ids are compiled into instrumented classes.
     * For tests of the recorder, which share one JVM.
     */
    public static void reset() {
        synchronized (LOCK) {
            FAILED_TRANSFORMS.clear();
            Arrays.fill(captures, null);
            depth = 0;
            openTests = 0;
            fixtureClass = null;
            loadedCount = 0;
            fixtureLoads = 0;
            concurrentPlan = false;
            Arrays.fill(testBits, false);
            Arrays.fill(scannedBits, false);
            fixture.clear();
            plan.clear();
            LAZIES.clear();
            Arrays.fill(lazySites, null);
            for (Meta m : meta) {
                if (m != null) {
                    m.init = null;
                    m.writer = null;
                }
            }
            startGap();
        }
    }

    /**
     * Makes every witness hold everything that ran earlier in this JVM, in tests and between
     * them, instead of only the state this recorder can follow. Set before the first test.
     */
    public static void setCumulative(boolean on) {
        synchronized (LOCK) {
            cumulative = on;
        }
    }

    public static boolean isCumulative() {
        return cumulative;
    }

    /** Registers a canonical atom key (e.g. {@code M:com/foo/Bar#baz()V}) and returns a dense integer ID. */
    public static int registerAtom(String atomKey) {
        Integer existing = ATOM_TO_ID.get(atomKey);
        if (existing != null) {
            return existing;
        }
        synchronized (LOCK) {
            existing = ATOM_TO_ID.get(atomKey);
            if (existing != null) {
                return existing;
            }
            int id = NEXT_ID.get();
            if (id >= idToAtom.length) {
                grow(idToAtom.length * 2);
            }
            idToAtom[id] = atomKey;
            NEXT_ID.set(id + 1);
            ATOM_TO_ID.put(atomKey, id);
            return id;
        }
    }

    /**
     * Registers a static field and returns the id its reads ({@link #hit}) and writes
     * ({@link #staticWrite}) are reported with. A read counts as a use of the class.
     *
     * @param ownerInstrumented whether the class that declares it gets probes (and so has an {@code H:} atom)
     */
    public static int registerStaticField(String owner, String field, boolean ownerInstrumented) {
        int id = registerAtom("SR:" + owner + "#" + field);
        int ownerId = ownerInstrumented ? registerAtom("H:" + owner) : -1;
        synchronized (LOCK) {
            Meta m = metaFor(id);
            m.staticField = true;
            if (ownerId >= 0) m.owner = ownerId;
        }
        return id;
    }

    /** Tells which other instrumented classes ({@code H:} ids) a class extends or implements: a use of it is a use of them. */
    public static void registerSupers(int classId, int[] superIds) {
        synchronized (LOCK) {
            Meta m = metaFor(classId);
            if (m.supers == null) {
                m.supers = superIds.clone();
                return;
            }
            // Another class loader, or classes registered as nested
            for (int id : superIds) registerNested(classId, id);
        }
    }

    /** A use of the class {@code classId} is a use of the class {@code nestedId}, too. */
    public static void registerNested(int classId, int nestedId) {
        synchronized (LOCK) {
            Meta m = metaFor(classId);
            int[] ids = m.supers == null ? new int[0] : m.supers;
            for (int id : ids) {
                if (id == nestedId) return;
            }
            ids = Arrays.copyOf(ids, ids.length + 1);
            ids[ids.length - 1] = nestedId;
            m.supers = ids;
        }
    }

    /** Registers one call site of {@code kotlin.Lazy.getValue()}. */
    public static int registerLazySite() {
        int site = NEXT_LAZY_SITE.getAndIncrement();
        synchronized (LOCK) {
            if (site >= lazySites.length) {
                lazySites = Arrays.copyOf(lazySites, Math.max(site + 1, lazySites.length * 2));
            }
        }
        return site;
    }

    private static Meta metaFor(int id) {
        Meta m = meta[id];
        if (m == null) meta[id] = m = new Meta();
        return m;
    }

    private static void grow(int capacity) {
        idToAtom = Arrays.copyOf(idToAtom, capacity);
        meta = Arrays.copyOf(meta, capacity);
        marks = Arrays.copyOf(marks, capacity);
        fixture.bits = Arrays.copyOf(fixture.bits, capacity);
        plan.bits = Arrays.copyOf(plan.bits, capacity);
        Phase p = phase;
        boolean[] old = p.bits;
        boolean test = old == testBits;
        testBits = Arrays.copyOf(testBits, capacity);
        gapBits = Arrays.copyOf(gapBits, capacity);
        scannedBits = Arrays.copyOf(scannedBits, capacity);
        // A thread that read `sink` just before this may still write to the old array
        if (p.retired == null) p.retired = new ArrayList<>();
        p.retired.add(old);
        p.bits = test ? testBits : gapBits;
        if (depth == 0) sink = p.bits;
    }

    private static void absorbRetired(Phase p) {
        if (p.retired == null) return;
        boolean[] bits = p.bits;
        for (boolean[] old : p.retired) {
            for (int i = 0; i < old.length; i++) {
                if (old[i]) bits[i] = true;
            }
        }
        p.retired = null;
    }

    // ---- Probes --------------------------------------------------------------------------

    /**
     * A class of the repository was loaded: from now on reflection can find it without running its code. Every
     * later witness gets it if they are cumulative, else those of this test, or of the test class whose fixture
     * loads it. Only its declarations count, not what its initializer ran.
     *
     * @param byOwnCode between tests: code of the repository is running, not only a test engine
     */
    public static void classLoaded(int hierarchyAtomId, boolean byOwnCode) {
        if (!recordLoads) return;
        synchronized (LOCK) {
            if (loadedCount == loadedClasses.length) {
                loadedClasses = Arrays.copyOf(loadedClasses, loadedCount * 2);
                loadedIn = Arrays.copyOf(loadedIn, loadedCount * 2);
            }
            loadedIn[loadedCount] = openTests > 0 ? phase.startClock : byOwnCode ? BY_OWN_CODE : 0;
            loadedClasses[loadedCount++] = hierarchyAtomId;
        }
    }

    /** Whether witnesses hold classes that were only loaded. {@code axiom audit} compares what ran. */
    public static void configureLoads(boolean on) {
        recordLoads = on;
    }

    /** Whether a test is running. Classes are also loaded before the first one, when a test engine looks for tests. */
    public static boolean inTest() {
        return openTests > 0;
    }

    /** Ultra-hot sticky probe invoked from instrumented method entries, static field reads & {@code <clinit>}. */
    public static void hit(int atomId) {
        boolean[] probes = sink;
        if (atomId >= 0 && atomId < probes.length) {
            if (!probes[atomId]) {
                probes[atomId] = true;
            }
        } else {
            slowHit(atomId);
        }
    }

    /** An initializer is being captured, or the registry outgrew the array this thread saw. */
    private static void slowHit(int atomId) {
        if (atomId < 0) return;
        synchronized (LOCK) {
            if (depth > 0) {
                captures[depth - 1].ids.add(atomId);
                return;
            }
            boolean[] bits = phase.bits;
            if (atomId < bits.length) bits[atomId] = true;
        }
    }

    /** Records a hierarchy/vtable dependency ({@code H:<internalName>}) when a class is initialized or instantiated. */
    public static void hitHierarchy(int hierarchyAtomId) {
        hit(hierarchyAtomId);
    }

    /** Records a key-level Android/Compose resource read ({@code R:<module>:<type>:<key>}). */
    public static void recordResourceKey(String atomKey) {
        current.extras().dynamicAtoms.add(atomKey);
    }

    /**
     * A packaged resource file read by path ({@code Res.readBytes("files/a.json")}).
     *
     * <p>Code that decodes such a file nearly always keeps the result (a map of decoded pictures in
     * an object), where a later test of the same process finds it without another read. No probe can
     * see that, so the file is also recorded against the class that read it and the classes around
     * it: every test that runs code of one of them depends on the file from then on.
     */
    public static void recordResourceFile(String atomKey) {
        current.extras().dynamicAtoms.add(atomKey);
        String reader = StackWalker.getInstance().walk(frames -> frames
                .map(StackWalker.StackFrame::getClassName)
                .filter(c -> !c.startsWith("dev.axiom.") && !c.contains(".generated.resources.")
                        && ATOM_TO_ID.containsKey("H:" + c.replace('.', '/')))
                .findFirst().orElse(null));
        if (reader == null) return;
        for (String c = reader.replace('.', '/'); ; c = c.substring(0, c.lastIndexOf('$'))) {
            Integer id = ATOM_TO_ID.get("H:" + c);
            if (id != null) {
                synchronized (LOCK) {
                    Meta m = metaFor(id);
                    if (m.files == null) m.files = ConcurrentHashMap.newKeySet();
                    m.files.add(atomKey);
                }
            }
            if (c.lastIndexOf('$') <= c.lastIndexOf('/') + 1) return;
        }
    }

    /** Records a negative lookup witness ({@code N:<kind>:<name>}) when a class/resource/service is absent. */
    public static void recordNegativeLookup(String kind, String name) {
        current.extras().dynamicAtoms.add("N:" + kind + ":" + name);
    }

    /** Marks whatever is running as unsealed (e.g., unbounded reflection) so RTS never skips it unsoundly. */
    public static void recordTaint(String reason) {
        current.extras().taints.add(reason);
    }

    // ---- Static initializers --------------------------------------------------------------
    //
    // A class is initialized once per class loader, by whichever test touches it first (or by
    // no test at all: a field initializer of a test class, a @BeforeAll). The values it computes
    // stay in its static fields for every later test, which only reads them. So what the
    // initializer ran is recorded against the class, and every witness that uses the class
    // (H:<class>) is given it, transitively.

    /** First instruction of an instrumented {@code <clinit>}. */
    public static void enterInit(int classId) {
        synchronized (LOCK) {
            push(new Capture(classId, null, 0));
        }
    }

    /** Before every {@code RETURN} of an instrumented {@code <clinit>}. One that throws never gets here. */
    public static void exitInit(int classId) {
        synchronized (LOCK) {
            Thread t = Thread.currentThread();
            for (int i = depth - 1; i >= 0; i--) {
                Capture c = captures[i];
                if (c.classId == classId && c.thread == t) {
                    close(i);
                    return;
                }
            }
        }
    }

    // ---- kotlin.Lazy -----------------------------------------------------------------------
    //
    // `val x by lazy { ... }` is the same thing one level down: the initializer runs in the
    // first test that reads x, and later tests get the value. Call sites of Lazy.getValue() in
    // instrumented code are bracketed with lazyRead / lazyDone.

    /**
     * Before {@code lazy.getValue()}.
     *
     * @param initialized {@code lazy.isInitialized()}, asked by the call site
     * @return 0, or the token of the capture that {@link #lazyDone} must close
     */
    public static int lazyRead(Object lazy, boolean initialized, int site) {
        if (initialized) {
            Seen[] sites = lazySites;
            Seen seen = site >= 0 && site < sites.length ? sites[site] : null;
            if (seen == null || seen.clock != clock || !seen.refersTo(lazy)) {
                lazySeen(lazy, site);
            }
            return 0;
        }
        synchronized (LOCK) {
            int token = ++nextToken == 0 ? ++nextToken : nextToken;
            push(new Capture(-1, lazy, token));
            return token;
        }
    }

    /** After {@code lazy.getValue()} returned. An initializer that throws never gets here. */
    public static void lazyDone(int token) {
        if (token == 0) return;
        synchronized (LOCK) {
            for (int i = depth - 1; i >= 0; i--) {
                if (captures[i].token == token) {
                    close(i);
                    return;
                }
            }
        }
    }

    /** A read of a lazy that already holds its value: a dependency if it was computed before the current scope began. */
    private static void lazySeen(Object lazy, int site) {
        synchronized (LOCK) {
            Scope scope = depth > 0 ? captures[depth - 1] : phase;
            LazyInfo info = LAZIES.get(lazy);
            if (info != null && info.startClock < scope.startClock) {
                scope.extras().lazyDeps.add(info);
            }
            if (site >= 0 && site < lazySites.length) {
                lazySites[site] = new Seen(lazy, clock);
            }
        }
    }

    // ---- Static fields written outside static initializers ----------------------------------

    /**
     * A {@code PUTSTATIC} outside {@code <clinit>}: a memoized value, a lazily created singleton,
     * a fixture stored by {@code @BeforeAll}. Whoever reads the field in a later phase without
     * writing it first reads this phase's state, and inherits this phase's witness.
     */
    public static void staticWrite(int fieldId) {
        Meta[] metas = meta;
        Meta m = fieldId >= 0 && fieldId < metas.length ? metas[fieldId] : null;
        if (m == null || m.writer == phase) return;
        synchronized (LOCK) {
            Thread t = Thread.currentThread();
            for (int i = depth - 1; i >= 0; i--) {
                // A helper called by the field's own static initializer, on the thread running it
                if (m.owner >= 0 && captures[i].classId == m.owner && captures[i].thread == t) return;
            }
            Phase p = phase;
            Phase previous = m.writer;
            if (previous == p) return;
            if (previous != null && wasRead(p, fieldId)) {
                // Read before written: the old value came from `previous`
                p.extras().carried.add(previous);
                for (int i = 0; i < depth; i++) {
                    captures[i].extras().carried.add(previous);
                }
            }
            m.writer = p;
            p.wroteStatics = true;
            String name = idToAtom[fieldId];
            if (p.testId != null && name != null) {
                p.staticWrites.add(name.substring(3)); // without "SR:"
            }
        }
    }

    private static boolean wasRead(Phase p, int fieldId) {
        if (p.bits != null && fieldId < p.bits.length && p.bits[fieldId]) return true;
        for (int i = 0; i < depth; i++) {
            if (captures[i].ids.contains(fieldId)) return true;
        }
        return false;
    }

    // ---- Captures ---------------------------------------------------------------------------

    private static void push(Capture c) {
        if (depth == captures.length) captures = Arrays.copyOf(captures, depth * 2);
        captures[depth++] = c;
        c.startClock = ++clock;
        current = c;
        sink = NO_PROBES;
    }

    /** Ends capture {@code index} and, as incomplete, the ones its thread left open above it. */
    private static void close(int index) {
        Thread t = captures[index].thread;
        for (int j = depth - 1; j > index; j--) {
            if (captures[j].thread == t) closeOne(j, true);
        }
        closeOne(index, false);
    }

    private static void closeOne(int j, boolean incomplete) {
        Capture c = captures[j];
        // While c ran, hits also went to the captures other threads opened above it
        for (int k = j + 1; k < depth; k++) {
            for (int id : captures[k].ids.toSortedArray()) c.ids.add(id);
            c.absorb(captures[k].extrasOrNull());
        }
        int[] ids = c.ids.toSortedArray();
        Meta[] metas = meta;
        for (int id : ids) {
            Meta m = id < metas.length ? metas[id] : null;
            if (m != null && m.staticField && m.writer != null) {
                // The value it read was left there by that phase (possibly the one still running)
                c.extras().carried.add(m.writer);
            }
        }
        if (c.lazy == null) {
            Meta m = metaFor(c.classId);
            Closure closure = new Closure(ids, c.extrasOrNull(), incomplete, "class " + idToAtom[c.classId].substring(2));
            if (!sameAsRecorded(m.init, closure)) {
                closure.next = m.init;
                m.init = closure;
            }
        } else {
            // Incomplete: still running on another thread when a test ended, or it threw. One that
            // threw holds no value and is never read as computed; a reader of one that went on
            // to finish gets what ran up to here, and is tainted.
            Closure closure = new Closure(ids, c.extrasOrNull(), incomplete, "lazy");
            LazyInfo before = LAZIES.get(c.lazy);
            if (before != null) closure.next = before.closure; // two threads raced to read it first
            int start = before != null ? Math.min(before.startClock, c.startClock) : c.startClock;
            LAZIES.put(c.lazy, new LazyInfo(closure, start));
        }

        // What ran inside it also ran inside whatever it was nested in
        if (j > 0) {
            Capture parent = captures[j - 1];
            for (int id : ids) parent.ids.add(id);
            parent.absorb(c.extrasOrNull());
        } else {
            Phase p = phase;
            boolean[] bits = p.bits;
            for (int id : ids) {
                if (id < bits.length) bits[id] = true;
            }
            p.absorb(c.extrasOrNull());
        }

        System.arraycopy(captures, j + 1, captures, j, depth - j - 1);
        captures[--depth] = null;
        clock++;
        if (depth > 0) {
            current = captures[depth - 1];
        } else {
            current = phase;
            sink = phase.bits;
        }
    }

    /** A class is initialized once per class loader, almost always running the very same code. */
    private static boolean sameAsRecorded(Closure recorded, Closure closure) {
        for (Closure r = recorded; r != null; r = r.next) {
            if (r.extras == null && closure.extras == null && r.incomplete == closure.incomplete
                    && Arrays.equals(r.ids, closure.ids)) {
                return true;
            }
        }
        return false;
    }

    /** A test is starting or ending: whatever is still open either threw or runs on another thread. */
    private static void closeOpenCaptures() {
        for (int j = depth - 1; j >= 0; j--) {
            closeOne(j, true);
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
        if (name == null || name.isEmpty()) {
            recordTaint("REFLECTION_CLASS_FOR_NAME:" + site);
            return;
        }
        addLookup("CLASS", name, "", site);
    }

    /**
     * {@code ClassLoader.loadClass(name)}: records the lookup only when the runtime receiver is
     * actually a {@link ClassLoader} (guards fail-closed instrumentation of unresolved owners and
     * interface-dispatched calls).
     */
    public static void recordClassLoaderLookup(Object receiver, String name, String site) {
        if (!(receiver instanceof ClassLoader)) {
            return;
        }
        recordClassLookup(name, site);
    }

    /** Records a taint only when {@code receiver} is a {@link ClassLoader}. */
    public static void taintIfClassLoader(Object receiver, String reason) {
        if (receiver instanceof ClassLoader) {
            recordTaint(reason);
        }
    }

    /** Records a taint only when {@code receiver} is a {@link java.util.zip.ZipFile} or {@link java.util.zip.ZipInputStream}. */
    public static void taintIfArchive(Object receiver, String reason) {
        if (receiver instanceof java.util.zip.ZipFile || receiver instanceof java.util.zip.ZipInputStream) {
            recordTaint(reason);
        }
    }

    /**
     * Caches whether a {@link java.net.URLConnection} subclass overrides {@code getURL()}. Standard
     * JDK connections inherit {@code URLConnection.getURL()} (a pure field read); custom subclasses
     * overriding {@code getURL()} are conservatively tainted without invoking their override.
     */
    private static final ClassValue<Boolean> OVERRIDES_GET_URL = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            try {
                for (Class<?> c = cls; c != null && c != java.net.URLConnection.class && c != Object.class; c = c.getSuperclass()) {
                    String n = c.getName();
                    if ("java.net.JarURLConnection".equals(n)
                            || "java.net.HttpURLConnection".equals(n)
                            || n.startsWith("sun.net.www.protocol.")) {
                        return Boolean.FALSE;
                    }
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        if ("getURL".equals(m.getName()) && m.getParameterCount() == 0) {
                            return Boolean.TRUE;
                        }
                    }
                }
                return Boolean.FALSE;
            } catch (Throwable t) {
                // e.g. NoClassDefFoundError from an unrelated method referencing an optional dependency
                return Boolean.TRUE;
            }
        }
    };

    /**
     * Records a taint when a {@link java.net.URL} or {@link java.net.URLConnection} can observe
     * archive contents or archive metadata:
     * <ul>
     *   <li>Any custom {@code URLConnection} overriding {@code getURL()} (tainted without invoking it).</li>
     *   <li>Any {@code jar:} metadata/header read ({@code metadataRead == true}), because JDK
     *       {@code JarURLConnection} headers such as {@code content-length} can expose the enclosing
     *       JAR's size even for a non-class entry.</li>
     *   <li>Any {@code jar:} content open targeting a {@code .class} entry, directory/root entry, or
     *       malformed {@code jar:} URL without {@code !/}.</li>
     *   <li>Any {@code file:} URL targeting an archive ({@code .jar}, {@code .zip}, {@code .aar}),
     *       {@code .class} file, or directory (e.g. {@code getCodeSource().getLocation().openStream()}).</li>
     * </ul>
     * Ordinary non-class resource streams (e.g. {@code jar:.../lib.jar!/a.txt} or {@code file:.../a.json})
     * stay sealed.
     */
    public static void taintIfArchiveUrl(Object receiver, boolean metadataRead, String reason) {
        try {
            java.net.URL url;
            if (receiver instanceof java.net.URL) {
                url = (java.net.URL) receiver;
            } else if (receiver instanceof java.net.URLConnection) {
                if (Boolean.TRUE.equals(OVERRIDES_GET_URL.get(receiver.getClass()))) {
                    recordTaint(reason);
                    return;
                }
                url = ((java.net.URLConnection) receiver).getURL();
                if (url == null) {
                    if (receiver instanceof java.net.JarURLConnection) {
                        recordTaint(reason);
                    }
                    return;
                }
                if (metadataRead && (receiver instanceof java.net.JarURLConnection
                        || "jar".equalsIgnoreCase(url.getProtocol()))) {
                    recordTaint(reason);
                    return;
                }
            } else {
                return;
            }
            if (url == null) {
                return;
            }
            String proto = url.getProtocol();
            if ("jar".equalsIgnoreCase(proto)) {
                if (metadataRead) {
                    recordTaint(reason);
                    return;
                }
                String file = url.getFile();
                if (file == null) {
                    recordTaint(reason);
                    return;
                }
                int sep = file.indexOf("!/");
                if (sep < 0) {
                    recordTaint(reason);
                    return;
                }
                String entry = decodeJarUrlEntry(file.substring(sep + 2));
                if (entry == null
                        || entry.isEmpty()
                        || entry.endsWith("/")
                        || entry.toLowerCase(java.util.Locale.ROOT).endsWith(".class")) {
                    recordTaint(reason);
                }
            } else if ("file".equalsIgnoreCase(proto)) {
                String path = url.getPath();
                if (path == null) {
                    recordTaint(reason);
                    return;
                }
                String decoded = decodeJarUrlEntry(path);
                if (decoded == null || decoded.isEmpty() || decoded.endsWith("/")) {
                    recordTaint(reason);
                    return;
                }
                String lower = decoded.toLowerCase(java.util.Locale.ROOT);
                if (lower.endsWith(".jar")
                        || lower.endsWith(".zip")
                        || lower.endsWith(".aar")
                        || lower.endsWith(".class")) {
                    recordTaint(reason);
                } else {
                    // `file.toURI().toURL().openStream()`. Resources are looked up by name, and build output is no source
                    recordFileStat(decoded, false, reason.substring(reason.indexOf(':') + 1));
                }
            }
        } catch (Throwable t) {
            recordTaint(reason);
        }
    }

    /**
     * Records a taint when a filesystem metadata or raw-channel call targets an archive
     * ({@code .jar}, {@code .zip}, {@code .aar}), a {@code .class} file, a non-default
     * {@link java.nio.file.FileSystem} (e.g. a mounted ZIP filesystem), or a custom {@link File}/
     * {@link Path} subclass (tainted conservatively without invoking overridable methods).
     * Ordinary non-archive files stay sealed.
     */
    public static void taintIfArchivePath(Object pathLike, String reason) {
        try {
            String pathStr;
            if (pathLike instanceof Path) {
                String clsName = pathLike.getClass().getName();
                if (!clsName.startsWith("sun.nio.fs.")) {
                    // ZIP-FS or custom Path implementation: conservatively taint without invoking overrides
                    recordTaint(reason);
                    return;
                }
                Path p = (Path) pathLike;
                if (p.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
                    recordTaint(reason);
                    return;
                }
                pathStr = p.toString();
            } else if (pathLike instanceof java.io.File) {
                if (pathLike.getClass() != java.io.File.class) {
                    // Custom File subclass may override getPath(): taint without invoking it
                    recordTaint(reason);
                    return;
                }
                pathStr = ((java.io.File) pathLike).getPath();
            } else if (pathLike instanceof String) {
                pathStr = (String) pathLike;
            } else {
                return;
            }
            if (pathStr == null) return;
            String lower = pathStr.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".jar")
                    || lower.endsWith(".zip")
                    || lower.endsWith(".aar")
                    || lower.endsWith(".class")) {
                recordTaint(reason);
            }
        } catch (Throwable t) {
            recordTaint(reason);
        }
    }

    /** Variant of {@link #taintIfArchivePath(Object, String)} for two-path calls like {@code Files.mismatch}. */
    public static void taintIfArchivePaths(Object pathA, Object pathB, String reason) {
        taintIfArchivePath(pathA, reason);
        taintIfArchivePath(pathB, reason);
    }

    /**
     * Checks a {@link java.lang.reflect.Constructor} about to be invoked via {@code Constructor.newInstance}.
     * Taints when constructing a sensitive archive/file/URL/loader class so reflective construction
     * (e.g. {@code RandomAccessFile.class.getConstructor(...).newInstance(...)}) cannot bypass tracking.
     */
    public static void checkReflectiveConstructor(java.lang.reflect.Constructor<?> ctor, String site) {
        try {
            if (ctor == null) return;
            Class<?> dc = ctor.getDeclaringClass();
            if (isSensitiveConstructorOwner(dc)) {
                recordTaint("REFLECTION_LOOKUP_CTOR:" + dc.getName() + ":" + site);
            }
        } catch (Throwable t) {
            recordTaint("REFLECTION_LOOKUP_CTOR:" + site);
        }
    }

    private static boolean isSensitiveConstructorOwner(Class<?> dc) {
        if (dc == null) return false;
        return java.io.RandomAccessFile.class.isAssignableFrom(dc)
                || java.io.FileInputStream.class.isAssignableFrom(dc)
                || java.io.FileReader.class.isAssignableFrom(dc)
                || java.util.zip.ZipFile.class.isAssignableFrom(dc)
                || java.util.zip.ZipInputStream.class.isAssignableFrom(dc)
                || java.net.URL.class == dc
                || java.net.URLConnection.class.isAssignableFrom(dc)
                || ClassLoader.class.isAssignableFrom(dc);
    }

    /**
     * Checks a {@link java.lang.reflect.Method} and runtime {@code target} about to be invoked via
     * {@code Method.invoke}. Checks both the declaring class and the runtime receiver's class so
     * interface-dispatched reflective calls on {@code ClassLoader}/{@code ZipFile}/{@code URLConnection}
     * subclasses cannot bypass recording, while ordinary reflective calls stay sealed.
     */
    public static void checkReflectiveMethod(java.lang.reflect.Method method, Object target, String site) {
        try {
            if (method == null) return;
            Class<?> dc = method.getDeclaringClass();
            String name = method.getName();
            if (isSensitiveLookupMethod(dc, name)) {
                recordTaint("REFLECTION_LOOKUP_METHOD:" + dc.getName() + "#" + name + ":" + site);
                return;
            }
            if (target != null && isSensitiveLookupMethod(target.getClass(), name)) {
                recordTaint("REFLECTION_LOOKUP_METHOD:" + target.getClass().getName() + "#" + name + ":" + site);
            }
        } catch (Throwable t) {
            recordTaint("REFLECTION_LOOKUP_METHOD:" + site);
        }
    }

    private static boolean isSensitiveLookupMethod(Class<?> dc, String name) {
        if (dc == null || name == null) return false;
        if (dc == Class.class) {
            return "forName".equals(name)
                    || "getResource".equals(name)
                    || "getResourceAsStream".equals(name);
        }
        if (ClassLoader.class.isAssignableFrom(dc)) {
            return "loadClass".equals(name)
                    || "findClass".equals(name)
                    || "findSystemClass".equals(name)
                    || "findLoadedClass".equals(name)
                    || "getResource".equals(name)
                    || "getResources".equals(name)
                    || "getResourceAsStream".equals(name)
                    || "resources".equals(name)
                    || "findResource".equals(name)
                    || "findResources".equals(name)
                    || "getSystemResource".equals(name)
                    || "getSystemResources".equals(name)
                    || "getSystemResourceAsStream".equals(name);
        }
        if (dc == Module.class) {
            return "getResourceAsStream".equals(name);
        }
        if (dc == java.lang.invoke.MethodHandles.Lookup.class) {
            return "findClass".equals(name)
                    || "findVirtual".equals(name)
                    || "findStatic".equals(name)
                    || "findSpecial".equals(name)
                    || "findConstructor".equals(name)
                    || "unreflect".equals(name)
                    || "unreflectConstructor".equals(name)
                    || "bind".equals(name);
        }
        if (dc == java.lang.invoke.MethodType.class) {
            return "fromMethodDescriptorString".equals(name);
        }
        if (java.lang.constant.ConstantDesc.class.isAssignableFrom(dc)) {
            return "resolveConstantDesc".equals(name);
        }
        if ("java.beans.Beans".equals(dc.getName())) {
            return "instantiate".equals(name);
        }
        if (dc == java.util.ServiceLoader.class) {
            return "load".equals(name);
        }
        if (java.util.zip.ZipFile.class.isAssignableFrom(dc)) {
            return "entries".equals(name)
                    || "stream".equals(name)
                    || "versionedStream".equals(name)
                    || "getEntry".equals(name)
                    || "getJarEntry".equals(name)
                    || "getInputStream".equals(name)
                    || "size".equals(name);
        }
        if (java.util.zip.ZipInputStream.class.isAssignableFrom(dc)) {
            return "getNextEntry".equals(name) || "getNextJarEntry".equals(name);
        }
        if (dc == java.nio.file.FileSystems.class) {
            return "newFileSystem".equals(name);
        }
        if (dc == java.net.URL.class) {
            return "openStream".equals(name)
                    || "openConnection".equals(name)
                    || "getContent".equals(name);
        }
        if (java.net.URLConnection.class.isAssignableFrom(dc)) {
            return "connect".equals(name)
                    || "getInputStream".equals(name)
                    || "getContent".equals(name)
                    || "getContentLength".equals(name)
                    || "getContentLengthLong".equals(name)
                    || "getContentType".equals(name)
                    || "getContentEncoding".equals(name)
                    || "getExpiration".equals(name)
                    || "getDate".equals(name)
                    || "getLastModified".equals(name)
                    || "getHeaderFields".equals(name)
                    || "getHeaderField".equals(name)
                    || "getHeaderFieldKey".equals(name)
                    || "getHeaderFieldInt".equals(name)
                    || "getHeaderFieldLong".equals(name)
                    || "getHeaderFieldDate".equals(name)
                    || "getJarFile".equals(name)
                    || "getJarEntry".equals(name);
        }
        if (dc == java.nio.file.Files.class) {
            return "size".equals(name)
                    || "getLastModifiedTime".equals(name)
                    || "readAttributes".equals(name)
                    || "getAttribute".equals(name)
                    || "getFileAttributeView".equals(name)
                    || "copy".equals(name)
                    || "mismatch".equals(name)
                    || "probeContentType".equals(name)
                    || "find".equals(name)
                    || "walkFileTree".equals(name)
                    || "walk".equals(name)
                    || "list".equals(name)
                    || "newDirectoryStream".equals(name)
                    || "newByteChannel".equals(name)
                    || "readString".equals(name)
                    || "readAllBytes".equals(name)
                    || "readAllLines".equals(name)
                    || "newInputStream".equals(name)
                    || "newBufferedReader".equals(name)
                    || "lines".equals(name);
        }
        if (java.io.File.class.isAssignableFrom(dc)) {
            return "length".equals(name) || "lastModified".equals(name) || "list".equals(name) || "listFiles".equals(name);
        }
        if (dc == java.nio.channels.FileChannel.class
                || dc == java.nio.channels.AsynchronousFileChannel.class) {
            return "open".equals(name);
        }
        if (java.nio.file.spi.FileSystemProvider.class.isAssignableFrom(dc)) {
            return "newFileSystem".equals(name)
                    || "newInputStream".equals(name)
                    || "newFileChannel".equals(name)
                    || "newAsynchronousFileChannel".equals(name)
                    || "newByteChannel".equals(name)
                    || "readAttributes".equals(name)
                    || "getFileAttributeView".equals(name)
                    || "copy".equals(name);
        }
        if (dc == System.class) {
            return "getenv".equals(name);
        }
        if (dc == java.lang.reflect.Method.class) {
            return "invoke".equals(name);
        }
        if (dc == java.lang.reflect.Constructor.class) {
            return "newInstance".equals(name);
        }
        return false;
    }

    /** Percent-decodes a jar/file URL entry name; returns null on malformed percent escapes (fail closed). */
    private static String decodeJarUrlEntry(String raw) {
        if (raw.indexOf('%') < 0) return raw;
        int len = raw.length();
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) return null;
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) return null;
                baos.write((hi << 4) | lo);
                i += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(raw.charAt(i + 1))) {
                byte[] utf8 = raw.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                baos.write(utf8, 0, utf8.length);
                i++;
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                baos.write(utf8, 0, utf8.length);
            }
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    /**
     * Caches whether a {@link ClassLoader} subclass declares any custom resource-lookup override.
     * Standard JDK loaders are pure/idempotent; custom overrides may be stateful and must NOT be
     * invoked a second time by the probe.
     */
    private static final ClassValue<Boolean> CUSTOM_RESOURCE_LOADER = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            try {
                for (Class<?> c = cls; c != null && c != ClassLoader.class && c != Object.class; c = c.getSuperclass()) {
                    String n = c.getName();
                    if ("java.net.URLClassLoader".equals(n)
                            || "java.security.SecureClassLoader".equals(n)
                            || n.startsWith("jdk.internal.loader.")
                            // Looks in its parent, then in the android-all jar; keeps no state
                            || "org.robolectric.internal.bytecode.SandboxClassLoader".equals(n)) {
                        return Boolean.FALSE;
                    }
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        String mn = m.getName();
                        if ("getResource".equals(mn)
                                || "getResources".equals(mn)
                                || "getResourceAsStream".equals(mn)
                                || "resources".equals(mn)
                                || "findResource".equals(mn)
                                || "findResources".equals(mn)) {
                            return Boolean.TRUE;
                        }
                    }
                }
                return Boolean.FALSE;
            } catch (Throwable t) {
                // Fail closed if reflective inspection fails (e.g. missing optional dependency type)
                return Boolean.TRUE;
            }
        }
    };

    private static boolean hasCustomResourceLoaderInChain(ClassLoader loader) {
        for (ClassLoader cl = loader; cl != null; cl = cl.getParent()) {
            if (Boolean.TRUE.equals(CUSTOM_RESOURCE_LOADER.get(cl.getClass()))) {
                return true;
            }
        }
        return false;
    }

    /** Re-entrancy guard for {@link #recordResourceLookup} when an instrumented {@code ClassLoader} override is called. */
    private static final ThreadLocal<Boolean> IN_RESOURCE_PROBE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * {@code Class/ClassLoader.getResource*(name)}; {@code receiver} is the {@code Class} or
     * {@code ClassLoader} the call was made on, or null for {@code ClassLoader.getSystemResource*}.
     * A resource that is not found on the JVM's own class path is recorded with the name of that class
     * path and the JVM's options ({@link #ABSENT}): with a manifest, {@code axiom snapshot} can watch it. Any other loader may
     * look anywhere, so the lookup is a taint (Android's own optional data excepted,
     * {@link #isFrameworkOnlyResource}).
     * Custom {@link ClassLoader} overrides are conservatively tainted without re-invoking the loader
     * so stateful overrides execute exactly once.
     */
    public static void recordResourceLookup(Object receiver, String name, boolean all, String site) {
        if (receiver != null && !(receiver instanceof Class<?>) && !(receiver instanceof ClassLoader)) {
            return;
        }
        if (Boolean.TRUE.equals(IN_RESOURCE_PROBE.get())) {
            return;
        }
        IN_RESOURCE_PROBE.set(Boolean.TRUE);
        try {
            if (name == null) {
                recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                return;
            }
            ClassLoader checkLoader = receiver instanceof Class<?>
                    ? ((Class<?>) receiver).getClassLoader()
                    : (receiver instanceof ClassLoader
                            ? (ClassLoader) receiver : ClassLoader.getSystemClassLoader());
            if (hasCustomResourceLoaderInChain(checkLoader)) {
                recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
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
                if (u != null) urls.append(served(u));
            } else {
                ClassLoader loader = receiver instanceof ClassLoader
                        ? (ClassLoader) receiver : ClassLoader.getSystemClassLoader();
                if (all) {
                    java.util.Enumeration<java.net.URL> found = loader.getResources(name);
                    while (found.hasMoreElements()) {
                        if (urls.length() > 0) urls.append(' ');
                        urls.append(served(found.nextElement()));
                    }
                } else {
                    java.net.URL u = loader.getResource(name);
                    if (u != null) urls.append(served(u));
                }
            }
            if (urls.length() == 0 && !isFrameworkOnlyResource(absolute, site)) {
                if (!looksOnlyOnClassPath(receiver, checkLoader)) {
                    recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                    return;
                }
                urls.append(ABSENT).append(classPathDigest());
            }
            addLookup("RES", absolute, urls.toString(), site);
        } catch (Throwable t) {
            recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
        } finally {
            IN_RESOURCE_PROBE.set(Boolean.FALSE);
        }
    }

    /** Before the {@link #classPathDigest} in the third field of a lookup that found nothing. */
    public static final String ABSENT = "absent:";
    /**
     * Between the name of a witness file and a digest: how the JVM with that digest was started. First
     * its class path, one entry per line, then {@link #JVM_OPTIONS}, then its options.
     */
    public static final String CLASSPATH_SUFFIX = ".classpath-";
    /** The line between the class path and the options. */
    public static final String JVM_OPTIONS = "--";
    /** As the JVM was started: tests can set the property. */
    private static final String CLASS_PATH = System.getProperty("java.class.path", "");
    /** Null until a lookup needs it, because reading the options loads the management classes. */
    private static volatile String jvmStart;
    private static volatile String classPathDigest;

    private static String jvmStart() {
        StringBuilder out = new StringBuilder();
        for (String entry : CLASS_PATH.split(java.io.File.pathSeparator, -1)) {
            out.append(encodeField(new java.io.File(entry).getAbsolutePath())).append('\n');
        }
        out.append(JVM_OPTIONS).append('\n');
        // What the JVM parsed: with JAVA_TOOL_OPTIONS and the like, and the options in files instead of their names
        for (String option : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            out.append(encodeField(withoutValue(option))).append('\n');
        }
        return out.toString();
    }

    /** Values can be secret, and differ between the JVMs of one task. The jar of an agent is not a value. */
    public static String withoutValue(String option) {
        int eq = option.indexOf('=');
        String name = eq < 0 ? option : option.substring(0, eq + 1);
        if (!name.startsWith(JAVA_AGENT)) return name;
        String jar = name.substring(JAVA_AGENT.length(), eq < 0 ? name.length() : eq);
        return JAVA_AGENT + new java.io.File(jar).getAbsolutePath() + (eq < 0 ? "" : "=");
    }

    public static final String JAVA_AGENT = "-javaagent:";

    private static String classPathDigest() throws java.security.NoSuchAlgorithmException {
        String digest = classPathDigest;
        if (digest == null) {
            String start = jvmStart();
            digest = sha256Hex(start.getBytes(StandardCharsets.UTF_8));
            jvmStart = start;
            classPathDigest = digest;
        }
        return digest;
    }

    /** Whether the lookup went through the JDK's application loader, and no module hides resources from it. */
    private static boolean looksOnlyOnClassPath(Object receiver, ClassLoader loader) {
        return loader != null && loader == ClassLoader.getSystemClassLoader()
                && "jdk.internal.loader.ClassLoaders$AppClassLoader".equals(loader.getClass().getName())
                && !(receiver instanceof Class<?> && ((Class<?>) receiver).getModule().isNamed())
                && System.getProperty("jdk.module.path") == null;
    }

    /**
     * Android's ICU asks for optional locale data that no android-all jar has. Its package is the
     * framework's own, so the snapshot can watch the repository for a file that would turn up there.
     */
    public static boolean isFrameworkOnlyResource(String name, String site) {
        return name.startsWith(FRAMEWORK_RESOURCES) && site.startsWith(FRAMEWORK_RESOURCES);
    }

    /** Resources and classes of Android's own copy of ICU. */
    public static final String FRAMEWORK_RESOURCES = "android/icu/";

    /**
     * Files that say what machine this is (Linux distribution, kernel, certificates). They are not
     * the repository's, but their content can be compared: a test that read one runs again on a
     * machine where it differs.
     */
    public static boolean isMachineDescription(String absolutePath) {
        return absolutePath.startsWith("/etc/")
                || absolutePath.equals("/proc/version")
                || absolutePath.equals("/proc/cmdline");
    }

    /** What the test found at {@code file}; empty, which leaves the read untracked, if that cannot be told. */
    private static String digestOf(Path file) {
        try {
            if (!java.nio.file.Files.exists(file)) return SERVED_DIGEST + "absent";
            if (!java.nio.file.Files.isRegularFile(file)) return "";
            return SERVED_DIGEST + sha256Hex(java.nio.file.Files.readAllBytes(file));
        } catch (Exception e) {
            return "";
        }
    }

    private static String sha256Hex(byte[] content) throws java.security.NoSuchAlgorithmException {
        StringBuilder sb = new StringBuilder(64);
        for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(content)) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    // ---- Files -----------------------------------------------------------------------------
    //
    // FILE is a read: the test stays unsealed if the file cannot be hashed again. TYPE asks what is at
    // a path. STAT is another question about a file, or a read that was not recorded before v0.12: it is tracked inside the
    // repository and, as before, not a dependency elsewhere. DIR and TREE are listings.
    // The third field of a lookup holds what the snapshot needs to know about the call (LOOKUP_*).

    /** The path is below {@code java.io.tmpdir}: a scratch file, unless the repository is there too. */
    public static final String LOOKUP_TEMPORARY = "temp";
    /** The call is in code that may be the repository's own, not in a library. */
    public static final String LOOKUP_OWN = "own";
    /** The path was a regular file at the time of the call. */
    public static final String LOOKUP_PRESENT = "present";

    /** Encoded absolute path by the path a call was given; "" for scratch files, which are no dependency. */
    private static final class Paths {
        static final int LIMIT = 4096;
        final String property;
        final String module;
        /** java.io.tmpdir as given and with links resolved. */
        final List<Path> temporary = new ArrayList<>(2);
        /** The entry of java.io.tmpdir that holds the module under test; null when it is elsewhere. */
        final String checkout;
        final ConcurrentHashMap<String, String> targets = new ConcurrentHashMap<>();

        Paths(String property, String module) {
            this.property = property;
            this.module = module;
            if (property != null && !property.isBlank()) {
                Path dir = Path.of(property).toAbsolutePath().normalize();
                temporary.add(dir);
                try {
                    Path real = dir.toRealPath();
                    if (!real.equals(dir)) temporary.add(real);
                } catch (IOException notThere) {
                    // then nothing is read from it either
                }
            }
            String inTemporary = null;
            try {
                Path at = Path.of(module != null ? module : "").toAbsolutePath().normalize();
                inTemporary = entryOf(at);
                if (inTemporary == null && Files.exists(at)) inTemporary = entryOf(at.toRealPath());
            } catch (IOException | RuntimeException unknown) {
                // no checkout below the temporary directory
            }
            checkout = inTemporary;
        }

        /** The name below java.io.tmpdir that {@code path} starts with; null when it is not below it. */
        String entryOf(Path path) {
            for (Path dir : temporary) {
                if (path.startsWith(dir) && path.getNameCount() > dir.getNameCount()) {
                    return path.getName(dir.getNameCount()).toString();
                }
            }
            return null;
        }
    }

    private static volatile Paths paths;

    private static Paths paths() {
        Paths p = paths;
        String property = System.getProperty("java.io.tmpdir");
        String module = taskDir;
        if (p == null || !java.util.Objects.equals(p.property, property) || !java.util.Objects.equals(p.module, module)) {
            paths = p = new Paths(property, module);
        }
        return p;
    }

    /** The path of a plain {@code String}, {@code File} or {@code Path}; null for subclasses, whose overrides are not called, and for other file systems. */
    private static String plainPath(Object pathLike) {
        if (pathLike instanceof String) return (String) pathLike;
        if (pathLike != null && pathLike.getClass() == java.io.File.class) return ((java.io.File) pathLike).getPath();
        if (pathLike instanceof Path && pathLike.getClass().getName().startsWith("sun.nio.fs.")
                && ((Path) pathLike).getFileSystem() == java.nio.file.FileSystems.getDefault()) {
            return pathLike.toString();
        }
        return null;
    }

    /** What a lookup of {@code path} names: see {@link Paths}. Null when a link before {@code ..} hides which file it is. */
    private static String lookupTarget(Paths known, String path) throws IOException {
        String target = known.targets.get(path);
        if (target != null) return target;
        Path given = Path.of(path).toAbsolutePath();
        Path abs = given.normalize();
        if (!abs.equals(given) && !sameFile(given, abs)) return null;
        String entry = known.entryOf(abs);
        target = entry != null && !entry.equals(known.checkout) ? "" : encodeField(abs.toString());
        if (known.targets.size() >= Paths.LIMIT) known.targets.clear();
        known.targets.put(path, target);
        return target;
    }

    /**
     * normalize() takes "link/.." away without following the link: that can be another file than the
     * one read, and its content must not vouch for the test.
     */
    private static boolean sameFile(Path given, Path normalized) throws IOException {
        if (Files.exists(given)) return given.toRealPath().equals(normalized.toRealPath());
        Path prefix = given.getRoot();
        for (Path name : given) {
            if ("..".equals(name.toString()) && Files.isSymbolicLink(prefix)) return false;
            prefix = "..".equals(name.toString()) ? prefix.resolve(name).normalize() : prefix.resolve(name);
        }
        return true;
    }

    private static boolean isArchiveOrClass(String path) {
        int dot = path.length() - 4;
        return path.regionMatches(true, dot, ".jar", 0, 4) || path.regionMatches(true, dot, ".zip", 0, 4)
                || path.regionMatches(true, dot, ".aar", 0, 4)
                || path.regionMatches(true, path.length() - 6, ".class", 0, 6);
    }

    /** A file read; {@code pathLike} is the {@code String}, {@code File} or {@code Path} handed to the read call. */
    public static void recordFileRead(Object pathLike, String site) {
        try {
            String path = plainPath(pathLike);
            if (path == null) { // FileDescriptor, ZIP-FS, custom File or Path, null: not something to hash later
                recordTaint("FILESYSTEM_READ:" + site);
                return;
            }
            if (isArchiveOrClass(path)) {
                // Always taint raw archive/class reads even under java.io.tmpdir (e.g. repos checked out in /tmp)
                recordTaint("ARCHIVE_ENUMERATION:" + site);
                return;
            }
            Paths known = paths();
            String target = lookupTarget(known, path);
            if (target == null) {
                recordTaint("FILESYSTEM_READ:" + site);
                return;
            }
            if (target.isEmpty()) return;
            String observed = known.checkout != null ? temporaryMark(known, target) : "";
            if (isMachineDescription(target)) observed = digestOf(Path.of(decodeField(target)));
            addEncodedLookup("FILE", target, observed, site);
        } catch (Throwable t) {
            recordTaint("FILESYSTEM_READ:" + site);
        }
    }

    private static String temporaryMark(Paths known, String target) {
        return known.entryOf(Path.of(decodeField(target))) != null ? LOOKUP_TEMPORARY : "";
    }

    /** {@code exists}, {@code isDirectory} and the like. */
    public static void recordFileType(Object pathLike, boolean own, String site) {
        recordPath("TYPE", pathLike, own, site);
    }

    /** {@code length}, {@code copy} and other calls whose outcome follows from the content. */
    public static void recordFileStat(Object pathLike, boolean own, String site) {
        recordPath("STAT", pathLike, own, site);
    }

    /** @param kind {@code DIR}; {@code TREE} when recursive */
    public static void recordListing(Object pathLike, String kind, boolean own, String site) {
        recordPath(kind, pathLike, own, site);
    }

    /** A question whose answer a hash of the content does not hold (is it executable?). */
    public static void recordFileMode(Object pathLike, boolean own, String site) {
        recordPath("MODE", pathLike, own, site);
    }

    /**
     * A channel or {@code RandomAccessFile}, opened with {@code mode}: a {@code String}, an
     * {@code OpenOption[]} or a {@code Set} of options. One that can only write reads nothing, and
     * one that can do both is mostly the test's own output.
     */
    public static void recordFileOpen(Object pathLike, Object mode, boolean own, String site) {
        try {
            boolean writes;
            boolean reads;
            if (mode instanceof String) {
                reads = true;
                writes = ((String) mode).indexOf('w') >= 0;
            } else {
                java.util.Collection<?> options = mode instanceof Object[]
                        ? Arrays.asList((Object[]) mode) : new HashSet<>((java.util.Collection<?>) mode);
                writes = options.contains(StandardOpenOption.WRITE) || options.contains(StandardOpenOption.APPEND);
                reads = !writes || options.contains(StandardOpenOption.READ);
            }
            if (!reads) return;
            if (own && !writes) recordFileRead(pathLike, site);
            else recordPath("STAT", pathLike, own, site);
        } catch (Throwable t) {
            // The call itself is about to fail, or is made with options of its own
            recordPath("STAT", pathLike, own, site);
        }
    }

    private static void recordPath(String kind, Object pathLike, boolean own, String site) {
        try {
            String path = plainPath(pathLike);
            if (path == null) {
                // A subclass of File can name any file. Other file systems are archives, tainted where they
                // are opened, or in memory
                if (own && pathLike instanceof java.io.File) recordTaint("FILESYSTEM_METADATA:" + site);
                return;
            }
            Paths known = paths();
            String target = lookupTarget(known, path);
            if (target == null) {
                if (own) recordTaint("FILESYSTEM_METADATA:" + site);
                return;
            }
            if (target.isEmpty()) return;
            String about = own ? LOOKUP_OWN : "";
            if (own && isBuildOutput(target) && new java.io.File(path).isFile()) about += " " + LOOKUP_PRESENT;
            if (known.checkout != null) about += " " + temporaryMark(known, target);
            addEncodedLookup(kind, target, about.trim(), site);
        } catch (Throwable t) {
            if (own) recordTaint("FILESYSTEM_METADATA:" + site);
        }
    }

    private static boolean isBuildOutput(String path) {
        return path.contains("/build/") || path.contains("/target/") || path.contains("/.") || path.contains("/node_modules/") || path.contains("%5c");
    }

    // Stand-ins for method references (File::isFile), which leave no call to put a probe in front of

    public static boolean exists(java.io.File f) {
        recordFileType(f, true, "File::exists");
        return f.exists();
    }

    public static boolean isFile(java.io.File f) {
        recordFileType(f, true, "File::isFile");
        return f.isFile();
    }

    public static boolean isDirectory(java.io.File f) {
        recordFileType(f, true, "File::isDirectory");
        return f.isDirectory();
    }

    public static boolean isHidden(java.io.File f) {
        recordFileType(f, true, "File::isHidden");
        return f.isHidden();
    }

    public static boolean canRead(java.io.File f) {
        recordFileType(f, true, "File::canRead");
        return f.canRead();
    }

    public static boolean canWrite(java.io.File f) {
        recordFileType(f, true, "File::canWrite");
        return f.canWrite();
    }

    public static String[] list(java.io.File f) {
        recordListing(f, "DIR", true, "File::list");
        return f.list();
    }

    public static java.io.File[] listFiles(java.io.File f) {
        recordListing(f, "DIR", true, "File::listFiles");
        return f.listFiles();
    }

    public static java.util.stream.Stream<Path> list(Path p) throws IOException {
        recordListing(p, "DIR", true, "Files::list");
        return Files.list(p);
    }

    public static boolean isReadable(Path p) {
        recordFileType(p, true, "Files::isReadable");
        return Files.isReadable(p);
    }

    public static boolean isSymbolicLink(Path p) {
        recordFileType(p, true, "Files::isSymbolicLink");
        return Files.isSymbolicLink(p);
    }

    // ---- Calls made by Groovy ----------------------------------------------------------------

    private static final ClassValue<Integer> OWN_GROOVY_CONSTANT = new ClassValue<Integer>() {
        @Override
        protected Integer computeValue(Class<?> type) {
            // Without a code source or from a JDK loader it is no class of the repository
            boolean jdk = type.isArray() || type.isPrimitive() || type.getClassLoader() == null
                    || type.getClassLoader() == ClassLoader.getPlatformClassLoader();
            return jdk ? -1 : registerAtom("H:" + type.getName().replace('.', '/'));
        }
    };

    /** A class named in Groovy code: its constants and static methods are found by name when the code runs. */
    public static void recordGroovyClass(Class<?> type) {
        int id = OWN_GROOVY_CONSTANT.get(type);
        if (id < 0) return;
        hit(id);
        // A value an earlier test left in a static field is only seen where the bytecode reads the field
        if (!cumulative) recordTaint("GROOVY_STATIC_STATE");
    }

    /**
     * A call Groovy is about to look up by name.
     *
     * @param name a {@code String}, or the call site that knows it
     * @param spread the call is made on each element of {@code receiver}
     */
    public static void recordGroovyCall(Object receiver, Object name, Object first, boolean spread, String site) {
        if (receiver == null) return;
        // Names made at run time and Spock's conditions hand all arguments over in an array
        if (first instanceof Object[]) first = ((Object[]) first).length == 0 ? null : ((Object[]) first)[0];
        if (spread && receiver instanceof Iterable && !(receiver instanceof Path)) {
            for (Object each : (Iterable<?>) receiver) recordGroovyCall(each, name, first, false, site);
            return;
        }
        if (receiver instanceof java.io.File || receiver instanceof Path) {
            groovyFileCall(receiver, groovyName(name), site);
        } else if (receiver instanceof Class) {
            groovyStaticCall((Class<?>) receiver, groovyName(name), first, site);
        } else if (receiver instanceof ClassLoader) {
            String called = groovyName(name);
            if (called.isEmpty() || called.contains("esource")) groovyResource(receiver, called, first, site);
            else if (called.endsWith("Class")) recordClassLoaderLookup(receiver, first instanceof String ? (String) first : null, site);
        } else if (receiver instanceof java.lang.reflect.Method) {
            if (!"invoke".equals(groovyName(name))) return;
            checkReflectiveMethod((java.lang.reflect.Method) receiver, first, site);
        } else if (receiver instanceof java.util.zip.ZipFile || receiver instanceof java.util.zip.ZipInputStream) {
            recordTaint("ARCHIVE_ENUMERATION:" + site);
        } else {
            // `file.with { text }`: the closure hands the call to its delegate
            Class<?> parent = receiver.getClass().getSuperclass();
            if (parent == null || !"groovy.lang.Closure".equals(parent.getName())) return;
            try {
                Object delegate = parent.getMethod("getDelegate").invoke(receiver);
                if (delegate != receiver) recordGroovyCall(delegate, name, first, false, site);
            } catch (ReflectiveOperationException e) {
                recordTaint("GROOVY_CALL:" + site);
            }
        }
    }

    /** A reference to a method that takes the file as an argument: which file is not known here. */
    public static void recordGroovyPointer(Object receiver, String name, String site) {
        if (receiver == java.io.File.class || receiver == Path.class || receiver == Files.class) {
            recordTaint("FILESYSTEM_READ:" + site);
        }
    }

    private static String groovyName(Object name) {
        if (name == null || name instanceof String) return name == null ? "" : (String) name;
        try {
            return String.valueOf(name.getClass().getMethod("getName").invoke(name));
        } catch (ReflectiveOperationException e) {
            return ""; // then it can be any
        }
    }

    private static void groovyFileCall(Object file, String name, String site) {
        switch (name) {
            // Says nothing about the file, or only writes it
            case "name": case "getName": case "path": case "getPath": case "parent": case "getParent": case "parentFile":
            case "getParentFile": case "absolutePath": case "getAbsolutePath": case "absoluteFile": case "getAbsoluteFile":
            case "toAbsolutePath": case "canonicalPath": case "getCanonicalPath": case "canonicalFile":
            case "getCanonicalFile": case "fileName": case "getFileName": case "root": case "getRoot": case "fileSystem":
            case "getFileSystem": case "nameCount": case "getNameCount": case "toPath": case "toFile": case "toURI":
            case "toUri": case "toString": case "resolve": case "resolveSibling": case "relativize": case "normalize":
            case "startsWith": case "endsWith": case "equals": case "hashCode": case "compareTo": case "class":
            case "getClass": case "isAbsolute": case "absolute": case "with": case "tap": case "mkdir": case "mkdirs":
            case "delete": case "deleteDir": case "deleteOnExit": case "write": case "setText": case "setBytes":
            case "leftShift": case "append": case "withWriter": case "withPrintWriter": case "withOutputStream":
            case "newWriter": case "newPrintWriter": case "newOutputStream":
                return;
            case "exists": case "isFile": case "isDirectory": case "directory": case "file": case "isHidden": case "hidden":
            case "canRead": case "canWrite":
                recordFileType(file, true, site);
                return;
            case "length": case "size": case "lastModified":
                recordFileStat(file, true, site);
                return;
            case "canExecute":
                recordFileMode(file, true, site);
                return;
            default:
                if (new java.io.File(file.toString()).isDirectory()) recordListing(file, "TREE", true, site);
                else recordFileRead(file, site);
        }
    }

    private static void groovyStaticCall(Class<?> type, String name, Object first, String site) {
        boolean any = name.isEmpty();
        if (any || name.startsWith("getResource")) groovyResource(type, name, first, site);
        switch (type.getName()) {
            case "java.lang.System":
                if (any || "getenv".equals(name) || "env".equals(name)) recordTaint("ENV_VAR_LOOKUP:" + site);
                return;
            case "java.lang.Class":
                if (any || "forName".equals(name)) recordClassLookup(first instanceof String ? (String) first : null, site);
                return;
            case "java.lang.ClassLoader":
                if (any || name.startsWith("getSystemResource")) recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
                return;
            case "java.util.ServiceLoader":
                recordTaint("REFLECTION_SERVICE_LOADER:" + site);
                return;
            case "java.nio.file.Files":
                if (first instanceof Path) groovyFileCall(first, name, site);
                else if (any) recordTaint("FILESYSTEM_READ:" + site);
                return;
            case "io.github.classgraph.ClassGraph":
                recordTaint("ARCHIVE_ENUMERATION:" + site);
                return;
            case "java.nio.file.FileSystems":
                if (any || name.startsWith("new")) recordTaint("ARCHIVE_ENUMERATION:" + site);
                return;
            case "java.nio.channels.FileChannel": case "java.nio.channels.AsynchronousFileChannel":
                recordTaint("FILESYSTEM_READ:" + site);
                return;
            case "java.util.Scanner":
                if (!(first instanceof java.io.File) && !(first instanceof Path)) return;
                recordFileRead(first, site);
                return;
            case "java.io.FileInputStream": case "java.io.FileReader": case "java.io.RandomAccessFile":
            case "java.util.zip.ZipFile": case "java.util.jar.JarFile":
                recordFileRead(first, site);
                return;
            default:
        }
    }

    private static void groovyResource(Object receiver, String name, Object first, String site) {
        if (first instanceof String) {
            recordResourceLookup(receiver, (String) first, name.isEmpty() || name.contains("esources"), site);
        } else if (!name.isEmpty()) {
            recordTaint("CLASSPATH_RESOURCE_LOOKUP:" + site);
        }
    }

    // ---- Dynamic proxies ---------------------------------------------------------------------

    /**
     * Atoms of what a proxy of an interface can be asked by reflection: the interface, its methods
     * and the annotations on them. Set by the agent, which can read class files; null when the
     * interface cannot be read, empty for types that are not the repository's.
     */
    private static volatile java.util.function.Function<Class<?>, java.util.Collection<String>> contracts;

    public static void configureContracts(java.util.function.Function<Class<?>, java.util.Collection<String>> reader) {
        contracts = reader;
    }

    private static final int[] NO_ATOMS = new int[0];
    private static final int[] UNREADABLE = new int[0];

    private static final ClassValue<int[]> CONTRACT = new ClassValue<int[]>() {
        @Override
        protected int[] computeValue(Class<?> type) {
            java.util.function.Function<Class<?>, java.util.Collection<String>> reader = contracts;
            if (type.getClassLoader() == null || reader == null) return NO_ATOMS;
            java.util.Collection<String> atoms = reader.apply(type);
            if (atoms == null) return UNREADABLE;
            return atoms.stream().mapToInt(AxiomProbes::registerAtom).toArray();
        }
    };

    /** {@code Proxy.newProxyInstance(loader, interfaces, handler)}: the handler sees the interfaces' annotations. */
    public static void recordProxy(Class<?>[] interfaces, String site) {
        if (interfaces == null) return;
        try {
            for (Class<?> type : interfaces) {
                if (type == null) continue;
                int[] atoms = CONTRACT.get(type);
                if (atoms == UNREADABLE) recordTaint("DYNAMIC_PROXY:" + site);
                for (int id : atoms) hit(id);
            }
        } catch (Throwable t) {
            recordTaint("DYNAMIC_PROXY:" + site);
        }
    }

    /**
     * The witness of a whole test class also depends on the cases that did not run and that no engine reported
     * (disabled, or left out by a tag or group): on their declarations, here and in the classes above.
     */
    public static void recordTestClass(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) recordProxy(new Class<?>[] {c}, "test class");
    }

    /** {@code ServiceLoader.load(service)}: providers come from the thread's context class loader. */
    public static void recordServiceLookup(Class<?> service, String site) {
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
        try {
            if (service == null) {
                recordTaint("REFLECTION_SERVICE_LOADER:" + site);
                return;
            }
            ClassLoader cl = loader != null ? loader : ClassLoader.getSystemClassLoader();
            java.util.Enumeration<java.net.URL> found = cl.getResources("META-INF/services/" + service.getName());
            // A child-first loader (Robolectric's sandbox) reports the same file twice
            java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<>();
            while (found.hasMoreElements()) {
                urls.add(served(found.nextElement()));
            }
            addLookup("SVC", service.getName(), String.join(" ", urls), site);
        } catch (Throwable t) {
            recordTaint("REFLECTION_SERVICE_LOADER:" + site);
        }
    }

    /** Separates a URL from the SHA-256 of what it served, where {@code axiom snapshot} cannot open it. */
    public static final String SERVED_DIGEST = "#axiom-sha256=";

    /**
     * The URL as a lookup records it. A packaged app on a simulated device serves its resources
     * from a scheme of its own ({@code apksim:/app/...}), which means nothing outside that process,
     * so the digest of the content goes with it.
     */
    private static String served(java.net.URL url) {
        String text = url.toString();
        if (!"apksim".equals(url.getProtocol())) return text;
        try (java.io.InputStream in = url.openStream()) {
            return text + SERVED_DIGEST + sha256Hex(in.readAllBytes());
        } catch (Exception e) {
            return text; // without a digest the lookup stays untracked
        }
    }

    private static void addLookup(String kind, String target, String urls, String site) {
        addEncodedLookup(kind, encodeField(target), urls, site);
    }

    private static void addEncodedLookup(String kind, String target, String urls, String site) {
        current.extras().lookups.add(kind + "|" + target + "|" + encodeField(urls) + "|" + encodeField(site));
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

    /** Records a dynamic lookup ({@code Class.forName}, {@code getResource}, {@code ServiceLoader}) and taints if needed. */
    public static void recordDynamicLookup(String kind, String target) {
        if (target == null || target.isEmpty()) {
            recordTaint("DYNAMIC_" + kind + "_UNKNOWN");
            return;
        }
        current.extras().dynamicAtoms.add("L:" + kind + ":" + target);
    }

    // ---- Tests ---------------------------------------------------------------------------

    /**
     * The JUnit Platform is about to execute a test plan. What ran since the last test is test
     * discovery, which some engines use to run test code for every class of the plan at once
     * (JUnit 4 {@code @Parameters} under the vintage engine): every test of the plan gets it.
     */
    /** @return false when a test started this launcher: what it runs belongs to that test */
    public static boolean beginPlan() {
        synchronized (LOCK) {
            if (openTests > 0) return false;
            closeOpenCaptures();
            plan.clear();
            foldGap(plan);
            startGap();
            fixtureLoads = loadedCount;
            for (int i = 0; i < loadedCount; i++) {
                if (loadedIn[i] == BY_OWN_CODE) loadedIn[i] = BY_DISCOVERY_CODE;
            }
            return true;
        }
    }

    /** The JUnit Platform test plan about to run may execute tests in parallel. */
    public static void markConcurrent() {
        concurrentPlan = true;
    }

    public static void endPlan() {
        synchronized (LOCK) {
            if (openTests > 0) return;
            if (cumulative && plan.any) {
                // A later plan in this JVM runs after this discovery, and may read what it left
                boolean[] into = fixture.bits;
                boolean[] bits = plan.bits;
                for (int i = 0; i < Math.min(bits.length, into.length); i++) {
                    if (bits[i]) into[i] = true;
                }
                fixture.any = true;
            }
            if (cumulative) fixture.absorb(plan.extrasOrNull());
            plan.clear();
        }
    }

    public static void beginTest(String testId) {
        synchronized (LOCK) {
            if (openTests > 0) {
                // On the thread that started the open test, this is the same test reported again:
                // a JUnit 4 test under the JUnit Platform is reported by the RunNotifier hook and
                // by the listener, not always under the same id. (A launcher run by a test is told
                // apart no better, and gets the enclosing test's witness: a superset.) From another
                // thread, tests overlap in this JVM, and which of them ran what cannot be known.
                openTests++;
                if (Thread.currentThread() != phase.thread) {
                    phase.overlapped = true;
                    phase.extras().taints.add("CONCURRENT_TESTS");
                }
                return;
            }
            closeOpenCaptures();
            String testClass = testClassOf(testId);
            if (testClass != null && fixtureClass != null && !testClass.equals(fixtureClass)) {
                // Cumulative witnesses keep what the earlier classes of this JVM ran
                if (!cumulative) {
                    fixture.clear();
                    fixtureLoads = phase.loadsBefore;
                }
            }
            fixtureClass = testClass;
            lateTestHits();
            foldGap(fixture);

            Arrays.fill(testBits, 0, Math.min(NEXT_ID.get(), testBits.length), false);
            Phase p = new Phase(testId == null ? "null" : testId, testBits);
            p.startClock = ++clock;
            phase = p;
            current = p;
            sink = testBits;
            openTests = 1;
        }
    }

    public static List<String> endTest(String testId, boolean passed, long durationUs) {
        return endTest(testId, passed, durationUs, null);
    }

    /** @param ownTaint a reason that unseals this test but no later test of the JVM, or null */
    public static List<String> endTest(String testId, boolean passed, long durationUs, String ownTaint) {
        Result result;
        List<String> staticWrites;
        String resolvedId;
        boolean nothingOwn = false;
        synchronized (LOCK) {
            Phase p = phase;
            resolvedId = testId != null ? testId : String.valueOf(p.testId);
            boolean write;
            if (openTests == 0) {
                // A finish without a start: what this test ran is not known
                p.extras().taints.add("TEST_START_NOT_SEEN");
                result = expand(p, true);
                staticWrites = new ArrayList<>();
                write = true;
                if (cumulative) keep(p);
            } else if (openTests > 1) {
                openTests--;
                result = expand(p, true);
                staticWrites = new ArrayList<>(p.staticWrites);
                write = p.written.add(resolvedId) || p.overlapped || concurrentPlan;
            } else {
                closeOpenCaptures();
                lateGapHits(p);
                boolean[] own = p.bits;
                System.arraycopy(own, 0, scannedBits, 0, Math.min(Math.min(NEXT_ID.get(), own.length), scannedBits.length));
                result = expand(p, true);
                staticWrites = new ArrayList<>(p.staticWrites);
                write = p.written.add(resolvedId) || p.overlapped || concurrentPlan;
                p.result = result;
                // A test that hit no probe of its own (nothing it runs is instrumented) must not pass
                // for a recorded one because of what earlier classes of this JVM left in the witness.
                // Of this record only: the tests that follow know what they ran
                nothingOwn = cumulative && ranNothing(p);
                if (cumulative) keep(p);
                p.bits = null;
                openTests = 0;
                startGap();
            }
            if (!write) {
                return Arrays.asList(result.atoms); // already written under this id
            }
        }
        Collections.sort(staticWrites);
        List<String> atoms = Arrays.asList(result.atoms);
        List<String> taints = new ArrayList<>(Arrays.asList(result.taints));
        taints.addAll(FAILED_TRANSFORMS);
        if (Boolean.getBoolean("axiom.alwaysRun")) taints.add("EXTERNAL_STATE");
        if (nothingOwn && result.atoms.length > 0) taints.add("NOTHING_RECORDED");
        if (ownTaint != null) taints.add(ownTaint);
        writeWitnessRecord(resolvedId, passed, durationUs, taints, staticWrites,
                Arrays.asList(result.lookups), atoms);
        return atoms;
    }

    private static boolean ranNothing(Phase p) {
        boolean[] bits = p.bits;
        int count = Math.min(NEXT_ID.get(), bits.length);
        for (int i = 0; i < count; i++) {
            if (bits[i]) return false;
        }
        Extras x = p.extrasOrNull();
        return x == null || x.dynamicAtoms.isEmpty();
    }

    /** Cumulative witnesses: what a finished test ran is part of every later test's witness. */
    private static void keep(Phase p) {
        boolean[] bits = p.bits;
        if (bits == null) return;
        boolean[] into = fixture.bits;
        int count = Math.min(Math.min(NEXT_ID.get(), bits.length), into.length);
        for (int i = 0; i < count; i++) {
            if (bits[i]) {
                into[i] = true;
                fixture.any = true;
            }
        }
        fixture.absorb(p.extrasOrNull());
    }

    /**
     * Hits set in the last test's array after {@link #endTest} read it, by threads that outlived
     * the test: they ran in the gap, and go to it (and so to the tests that follow).
     */
    private static void lateTestHits() {
        Phase gap = phase;
        if (gap.testId != null || gap.bits == null) return;
        boolean[] into = gap.bits;
        boolean[] bits = testBits;
        boolean[] scanned = scannedBits;
        int count = Math.min(Math.min(NEXT_ID.get(), bits.length), Math.min(scanned.length, into.length));
        for (int i = 0; i < count; i++) {
            if (bits[i] && !scanned[i]) into[i] = true;
        }
    }

    /**
     * Hits set in the gap's array after {@link #beginTest} folded it into the fixture, by threads
     * that read {@link #sink} before the test started: they ran during the test. What was folded
     * is in the fixture, which every witness holds, so only hits missing from it are added.
     */
    private static void lateGapHits(Phase p) {
        boolean[] own = p.bits;
        if (own == null) return;
        boolean[] bits = gapBits;
        boolean[] fix = fixture.bits;
        int count = Math.min(Math.min(NEXT_ID.get(), bits.length), Math.min(fix.length, own.length));
        for (int i = 0; i < count; i++) {
            if (bits[i] && !fix[i]) own[i] = true;
        }
    }

    private static void startGap() {
        Arrays.fill(gapBits, 0, Math.min(NEXT_ID.get(), gapBits.length), false);
        Phase gap = new Phase(null, gapBits);
        gap.startClock = ++clock;
        gap.loadsBefore = loadedCount;
        phase = gap;
        current = gap;
        sink = gapBits;
    }

    /** Ends the stretch between two tests: what ran in it belongs to the tests that follow. */
    private static void foldGap(Shared target) {
        Phase gap = phase;
        if (gap.testId != null || gap.bits == null) return;
        absorbRetired(gap);
        boolean[] bits = gap.bits;
        boolean[] into = target.bits;
        Meta[] metas = meta;
        int count = Math.min(NEXT_ID.get(), bits.length);
        boolean any = false;
        for (int i = 0; i < count; i++) {
            if (bits[i]) {
                any = true;
                into[i] = true;
                Meta m = metas[i];
                if (m != null && m.staticField && m.writer != null && m.writer != gap) {
                    gap.extras().carried.add(m.writer);
                }
            }
        }
        if (gap.wroteStatics) {
            gap.result = expand(gap, false);
        }
        if (any) target.any = true;
        target.absorb(gap.extrasOrNull());
        gap.bits = null;
    }

    /**
     * The class whose fixtures a test shares: the top-level class of {@code fqcn#method}, or the
     * {@code [class:...]} / {@code [runner:...]} segment of a JUnit Platform unique id. Null when
     * it cannot be told, which keeps the fixture record growing rather than dropping any of it.
     */
    static String testClassOf(String testId) {
        if (testId == null) return null;
        String cls;
        if (testId.startsWith("[")) {
            int at = testId.indexOf("[class:");
            int skip = 7;
            if (at < 0) {
                at = testId.indexOf("[runner:");
                skip = 8;
            }
            int end = at < 0 ? -1 : testId.indexOf(']', at);
            if (end < 0) return null;
            cls = testId.substring(at + skip, end);
        } else {
            int hash = testId.indexOf('#');
            if (hash <= 0) return null;
            cls = testId.substring(0, hash);
        }
        int nested = cls.indexOf('$');
        return nested > 0 ? cls.substring(0, nested) : cls;
    }

    // ---- From probe hits to a witness -----------------------------------------------------

    /** The witness of {@code p}: its hits (with the fixture's and the plan's), and everything those stand for. */
    private static Result expand(Phase p, boolean withShared) {
        absorbRetired(p);
        Expansion x = new Expansion();
        boolean[] own = p.bits;
        boolean[] fix = withShared && fixture.any ? fixture.bits : null;
        boolean[] pre = withShared && plan.any ? plan.bits : null;
        Meta[] metas = meta;
        int count = Math.min(NEXT_ID.get(), own.length);
        for (int i = 0; i < count; i++) {
            if (own[i]) {
                Meta m = metas[i];
                if (m != null && m.staticField && m.writer != null && m.writer != p) {
                    x.carried.add(m.writer); // a value another phase left in a static field
                }
                x.add(i);
            } else if ((fix != null && fix[i]) || (pre != null && pre[i])) {
                x.add(i);
            }
        }
        x.addExtras(p.extrasOrNull());
        if (withShared) {
            x.addExtras(fixture.extrasOrNull());
            x.addExtras(plan.extrasOrNull());
            if (concurrentPlan && !cumulative) x.taints.add("CONCURRENT_TESTS");
        }
        return x.finish(p, withShared);
    }

    private static final class Expansion {
        private int[] ids = new int[256];
        private int n;
        private final Set<String> dynamicAtoms = new HashSet<>();
        private final Set<String> taints = new HashSet<>();
        private final Set<String> lookups = new HashSet<>();
        final Set<Phase> carried = new LinkedHashSet<>();
        private final Set<Closure> visited = new HashSet<>();
        private final ArrayDeque<Closure> queue = new ArrayDeque<>();

        void add(int id) {
            if (id < 0 || id >= marks.length || marks[id]) return;
            marks[id] = true;
            if (n == ids.length) ids = Arrays.copyOf(ids, n * 2);
            ids[n++] = id;
            Meta m = meta[id];
            if (m == null) return;
            if (m.owner >= 0) add(m.owner);
            if (m.supers != null) {
                for (int s : m.supers) add(s);
            }
            if (m.files != null) dynamicAtoms.addAll(m.files);
            enqueue(m.init);
        }

        private void enqueue(Closure chain) {
            for (Closure c = chain; c != null; c = c.next) {
                if (visited.add(c)) queue.add(c);
            }
        }

        void addExtras(Extras e) {
            if (e == null) return;
            dynamicAtoms.addAll(e.dynamicAtoms);
            taints.addAll(e.taints);
            lookups.addAll(e.lookups);
            carried.addAll(e.carried);
            for (LazyInfo lazy : e.lazyDeps) enqueue(lazy.closure);
        }

        Result finish(Phase self, boolean withLoaded) {
            Closure c;
            while ((c = queue.poll()) != null) {
                for (int id : c.ids) add(id);
                addExtras(c.extras);
                if (c.incomplete) taints.add("INITIALIZER_END_NOT_SEEN:" + c.label);
            }
            if (withLoaded) {
                for (int i = 0; i < loadedCount; i++) {
                    int in = loadedIn[i];
                    if (!cumulative && in != BY_DISCOVERY_CODE && in != self.startClock && (in > 0 || i < fixtureLoads)) continue;
                    int id = loadedClasses[i];
                    if (id >= marks.length || marks[id]) continue;
                    marks[id] = true;
                    if (n == ids.length) ids = Arrays.copyOf(ids, n * 2);
                    ids[n++] = id;
                }
            }
            Set<String> atoms = null;
            for (Phase earlier : carried) {
                if (earlier == self) continue;
                Result r = earlier.result;
                if (r == null) {
                    // Still running (another thread wrote the field): its witness does not exist yet
                    taints.add("STATIC_STATE_OF_UNFINISHED_PHASE");
                    continue;
                }
                if (atoms == null) atoms = new HashSet<>();
                Collections.addAll(atoms, r.atoms);
                Collections.addAll(taints, r.taints);
                Collections.addAll(lookups, r.lookups);
            }
            String[] names = idToAtom;
            Meta[] metas = meta;
            List<String> out = new ArrayList<>(n + dynamicAtoms.size());
            for (int k = 0; k < n; k++) {
                int id = ids[k];
                marks[id] = false;
                String name = names[id];
                Meta m = metas[id];
                if (name != null && (m == null || !m.staticField)) {
                    if (atoms == null) out.add(name);
                    else atoms.add(name);
                }
            }
            if (atoms == null) {
                out.addAll(dynamicAtoms);
            } else {
                atoms.addAll(dynamicAtoms);
                out.addAll(atoms);
            }
            Collections.sort(out);
            return new Result(out.toArray(new String[0]), sorted(taints), sorted(lookups));
        }

        private static String[] sorted(Set<String> set) {
            String[] a = set.toArray(new String[0]);
            Arrays.sort(a);
            return a;
        }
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
        sb.append("{\"test\":\"").append(escapeJson(testId));
        String tDir = taskDir;
        String tName = taskName;
        if (tDir != null && tName != null) {
            sb.append("\",\"task_dir\":\"").append(escapeJson(tDir))
                    .append("\",\"task_name\":\"").append(escapeJson(tName));
        }
        sb.append("\",\"passed\":").append(passed);
        if (observingArchUnit && !loadedArchUnit && cumulative && recorderCapabilityVersion >= 2) {
            sb.append(",\"archunit_absent\":true");
        }
        sb.append(",\"capture_v\":").append(captureVersion);
        if (cumulative) sb.append(",\"cumulative\":true");
        if (concurrentPlan) sb.append(",\"parallel\":true");
        int capV = recorderCapabilityVersion;
        if (capV > 0) {
            sb.append(",\"rec_v\":").append(capV);
        }
        if (externalUnprobed) sb.append(",\"ext\":true");
        String jvm = jvmId;
        if (jvm != null) sb.append(",\"jvm\":\"").append(jvm).append('"');
        sb.append(",\"duration_us\":").append(durationUs)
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
            try {
                // First the jars, so that no witness is without them
                StringBuilder jars = new StringBuilder();
                for (String jar; (jar = NEW_EXTERNAL_JARS.poll()) != null; ) jars.append(jar).append('\n');
                // Written even when empty: a list that is missing is a list that was lost
                if (externalUnprobed && (jars.length() > 0 || !jarsListed)) {
                    append(Path.of(out + EXTERNAL_JARS_SUFFIX), jars.toString());
                    jarsListed = true;
                }
                String digest = classPathDigest;
                if (digest != null) {
                    Path list = Path.of(out + CLASSPATH_SUFFIX + digest);
                    if (!java.nio.file.Files.exists(list)) append(list, jvmStart, true);
                }
                append(out, sb.toString());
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
