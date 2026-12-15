package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.runner.AxiomRunner;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Regression suite for the false failures found by the v0.3.0 field trial:
 * JUnit Platform classes failing with IllegalAccessException, and test names that
 * did not survive the trip from the golden store to the test framework.
 */
class V031RegressionTest {

    private static final String JUNIT4_TEST = "Lorg/junit/Test;";
    private static final String JUPITER_TEST = "Lorg/junit/jupiter/api/Test;";
    private static final String JUPITER_PARAM_TEST = "Lorg/junit/jupiter/params/ParameterizedTest;";

    // ---- JUnit Platform -------------------------------------------------------------------

    @Test
    void jupiterTestsRunThroughThePublicLauncherApi(@TempDir Path temp) throws Exception {
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("passes", true);
        methods.put("ends with space ", true);
        methods.put("breaks", false);
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/JupiterSampleTest", testClass("fixture/JupiterSampleTest", JUPITER_TEST, methods)));

        AxiomRunner.RunSummary ok = AxiomRunner.run(manifest, List.of(
                "fixture.JupiterSampleTest#passes",
                "fixture.JupiterSampleTest#ends with space "), null, 1);
        assertEquals(0, ok.failed(), () -> "passing Jupiter tests must not fail: " + ok.failures());
        assertEquals(2, ok.passed());

        AxiomRunner.RunSummary bad = AxiomRunner.run(manifest, List.of("fixture.JupiterSampleTest#breaks"), null, 1);
        assertEquals(1, bad.failed(), () -> "a failing Jupiter test must be reported: " + bad.failures());
        assertEquals(0, bad.passed());
        assertTrue(bad.failures().get(0).contains("boom"), bad.failures().toString());
    }

    @Test
    void jupiterTestMethodsWithParametersAreSelected(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/JupiterParamsTest", jupiterParameterizedClass("fixture/JupiterParamsTest")));

        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of("fixture.JupiterParamsTest#accepts"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        // One requested test, counted once (#23); both of its invocations ran
        assertEquals(1, s.passed());
        assertEquals(2, s.reconciliation().lines().get(0).invocations(), "both invocations of the parameterized method run");
    }

    @Test
    void aJupiterNameThatIsGoneIsCoveredByRunningItsClassAndAnEmptyClassFailsClosed(@TempDir Path temp) throws Exception {
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("passes", true);
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/JupiterSampleTest", testClass("fixture/JupiterSampleTest", JUPITER_TEST, methods),
                "fixture/JupiterEmptyTest", testClass("fixture/JupiterEmptyTest", JUPITER_TEST, Map.of())));

        // Renamed or removed since the ids were recorded: the class's current tests stand in, and a note says so
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of("fixture.JupiterSampleTest#removed"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(1, s.passed());
        assertTrue(s.notes().toString().contains("[removed]"), "never silently: " + s.notes());

        AxiomRunner.RunSummary none = AxiomRunner.run(manifest, List.of("fixture.JupiterEmptyTest#removed"), null, 1);
        assertEquals(1, none.failed(), "a request that leads to no test at all being run must not pass");
    }

    // ---- JUnit 4 names --------------------------------------------------------------------

    @Test
    void junit4NamesWithSpacesAndCommasRunInProcess(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp, Map.of("fixture/OddNamesTest", oddNamesClass()));
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, oddNameIds(), null, 1);
        assertOddNamesResult(s);
    }

    @Test
    void junit4NamesWithSpacesAndCommasSurviveTheForkedWorkerProtocol(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp, Map.of("fixture/OddNamesTest", oddNamesClass()));
        System.setProperty("axiom.runner.forked", "true");
        try {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, oddNameIds(), null, 2);
            assertOddNamesResult(s);
        } finally {
            System.clearProperty("axiom.runner.forked");
        }
    }

    @Test
    void junitParamsTestsWhoseUniqueIdDiffersFromTheirNameAreMatched(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp, Map.of());
        String cls = "dev.axiom.fixtures.JUnitParamsFixture";
        // Ids exactly as AxiomJUnit4Bridge records them: Description.getClassName()#getMethodName()
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                cls + "#adds(1, 2, 3) [0]",
                cls + "#adds(2, 3, 5) [1]",
                cls + "#plain"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(3, s.passed());

        // JUnitParams can only run a whole method; each id must still get its own verdict
        AxiomRunner.RunSummary mixed = AxiomRunner.run(manifest, List.of(
                cls + "#addsWithOneWrongRow(1, 1, 2) [0]",
                cls + "#addsWithOneWrongRow(2, 2, 5) [1]"), null, 1);
        assertEquals(1, mixed.passed(), mixed.failures().toString());
        assertEquals(1, mixed.failed(), mixed.failures().toString());
        assertTrue(mixed.failures().get(0).startsWith(cls + "#addsWithOneWrongRow(2, 2, 5) [1] -> "),
                mixed.failures().toString());

        // A parameter row that no longer exists is checked by running the method's current rows
        AxiomRunner.RunSummary edited = AxiomRunner.run(manifest, List.of(cls + "#adds(9, 9, 18) [7]"), null, 1);
        assertEquals(0, edited.failed(), edited.failures().toString());
        assertEquals(1, edited.passed());
        AxiomRunner.RunSummary editedBad = AxiomRunner.run(
                manifest, List.of(cls + "#addsWithOneWrongRow(9, 9, 18) [7]"), null, 1);
        assertEquals(1, editedBad.failed(), "a failing current row must fail the id it stands in for");

        // A method that no longer exists must fail
        AxiomRunner.RunSummary stale = AxiomRunner.run(manifest, List.of(cls + "#removed(9, 9, 18) [7]"), null, 1);
        assertEquals(1, stale.failed(), "an id that matches no test must fail");
    }

    // ---- Worker crashes -------------------------------------------------------------------

    @Test
    void aWorkerThatDiesIsRetriedPerClassSoOnlyTheKillerClassFails(@TempDir Path temp) throws Exception {
        Map<String, Boolean> good = new LinkedHashMap<>();
        good.put("passes", true);
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/GoodNeighbourTest", testClass("fixture/GoodNeighbourTest", JUNIT4_TEST, good),
                "fixture/KillsJvmTest", haltingClass("fixture/KillsJvmTest")));
        System.setProperty("axiom.runner.forked", "true");
        try {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                    "fixture.KillsJvmTest#halts",
                    "fixture.GoodNeighbourTest#passes"), null, 2);
            assertEquals(1, s.passed(), () -> "the class sharing a chunk with the crash must still pass: " + s.failures());
            assertEquals(1, s.failed(), s.failures().toString());
            assertTrue(s.failures().get(0).contains("terminated unexpectedly on fixture.KillsJvmTest"),
                    s.failures().toString());
            assertTrue(s.failures().get(0).contains("exit code 137"), "the failure says how the JVM went away");
        } finally {
            System.clearProperty("axiom.runner.forked");
        }
    }

    @Test
    void testsInNestedClassesAreFoundThroughTheirOuterClass(@TempDir Path temp) throws Exception {
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("passes", true);
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/OuterTest", testClass("fixture/OuterTest", JUNIT4_TEST, methods),
                "fixture/OuterTest$Inner", testClass("fixture/OuterTest$Inner", JUNIT4_TEST, methods)));
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                "fixture.OuterTest#passes", "fixture.OuterTest$Inner#passes"), null, 1);
        assertEquals(2, s.passed(), "a test in a nested class must not be dropped silently");
        assertEquals(0, s.failed(), s.failures().toString());
    }

    // ---- CLI test-id parsing --------------------------------------------------------------

    @Test
    void testIdFileKeepsEveryCharacterOfEachId(@TempDir Path temp) throws Exception {
        Path f = temp.resolve("selected.txt");
        Files.writeString(f, "com.x.ATest#ends with space \n\ncom.x.ATest#a, b\r\ncom.x.BTest#plain\n", StandardCharsets.UTF_8);
        assertEquals(
                List.of("com.x.ATest#ends with space ", "com.x.ATest#a, b", "com.x.BTest#plain"),
                AxiomRunner.readTestIdFile(f));
    }

    @Test
    void testsArgAcceptsAllFileAndList(@TempDir Path temp) throws Exception {
        Path f = temp.resolve("ids.txt");
        Files.writeString(f, "com.x.ATest#ends with space \n", StandardCharsets.UTF_8);
        assertEquals(List.of("com.x.ATest#ends with space "), AxiomRunner.parseTestsArg("@" + f));
        assertEquals(List.of("ALL"), AxiomRunner.parseTestsArg("all"));
        assertEquals(List.of("com.x.ATest#a", "com.x.BTest#b"), AxiomRunner.parseTestsArg("com.x.ATest#a, com.x.BTest#b"));
    }

    @Test
    void commaSeparatedTestIdsOnlySplitWhereANewIdStarts() {
        assertEquals(
                List.of("com.x.ATest#when a, then b", "com.x.BTest#plain",
                        "[engine:junit-jupiter]/[class:com.x.CTest]/[method:m()]"),
                AxiomRunner.splitTestIdList(
                        "com.x.ATest#when a, then b, com.x.BTest#plain,[engine:junit-jupiter]/[class:com.x.CTest]/[method:m()]"));
        assertEquals(List.of("ALL"), AxiomRunner.splitTestIdList("ALL"));
    }

    // ---- Worker sizing --------------------------------------------------------------------

    @Test
    void workerSizingKeepsEveryCpuBusyAndGivesUpHeapFirst() {
        long gib = 1024L * 1024L * 1024L;
        // Plenty of memory: one 2g worker per CPU
        AxiomRunner.WorkerSizing roomy = AxiomRunner.sizeWorkers(15, 46 * gib, null, null);
        assertEquals(15, roomy.workers());
        assertEquals("2g", roomy.heap());

        // Gradle daemons still alive on the 48 GB trial runner: keep all 15 workers, smaller heap
        AxiomRunner.WorkerSizing tight = AxiomRunner.sizeWorkers(15, 30 * gib, null, null);
        assertEquals(15, tight.workers());
        long tightHeap = AxiomRunner.parseMemorySize(tight.heap());
        assertTrue(tightHeap >= gib && tightHeap < 2 * gib, tight.heap());
        assertTrue(15 * (tightHeap + gib / 2) <= 30 * gib, "all workers must fit in what is available");

        // Too little for 15 workers even at the 1g floor: now the count drops
        AxiomRunner.WorkerSizing starved = AxiomRunner.sizeWorkers(15, 10 * gib, null, null);
        assertEquals("1g", starved.heap());
        assertEquals(5, starved.workers(), "2 GiB of the 10 are kept free");

        // Explicit flags are honoured
        assertEquals(15, AxiomRunner.sizeWorkers(15, 10 * gib, 15, "2g").workers());
        assertEquals("2g", AxiomRunner.sizeWorkers(15, 10 * gib, 15, "2g").heap());
        assertEquals(15, AxiomRunner.sizeWorkers(15, 10 * gib, 15, null).workers());
        assertEquals("1024m", AxiomRunner.sizeWorkers(15, 10 * gib, 15, null).heap());
        assertEquals(1, AxiomRunner.sizeWorkers(15, 10 * gib, null, "4g").workers());
        assertEquals(4, AxiomRunner.sizeWorkers(4, -1L, null, null).workers(), "unknown memory -> CPU count");

        assertEquals(2 * gib, AxiomRunner.parseMemorySize("2g"));
        assertEquals(1536L * 1024L * 1024L, AxiomRunner.parseMemorySize("1536m"));
    }

    @Test
    void availableMemoryHonoursCgroupLimitsAndIgnoresPageCache(@TempDir Path temp) throws Exception {
        long gib = 1024L * 1024L * 1024L;
        Path proc = Files.createDirectories(temp.resolve("proc/self")).getParent();
        Path cg = Files.createDirectories(temp.resolve("cgroup"));
        Files.writeString(proc.resolve("meminfo"), "MemTotal:       260046848 kB\nMemAvailable:   209715200 kB\n");

        // cgroup v2: the job's 48 GB limit sits on a parent; 20 GiB used, 6 GiB of it page cache
        Files.writeString(proc.resolve("self/cgroup"), "0::/actions_job/abc\n");
        Path job = Files.createDirectories(cg.resolve("actions_job"));
        Path leaf = Files.createDirectories(job.resolve("abc"));
        Files.writeString(leaf.resolve("memory.max"), "max\n");
        Files.writeString(leaf.resolve("memory.current"), (20 * gib) + "\n");
        Files.writeString(job.resolve("memory.max"), "48000000000\n");
        Files.writeString(job.resolve("memory.current"), (20 * gib) + "\n");
        Files.writeString(job.resolve("memory.stat"), "anon " + (14 * gib) + "\ninactive_file " + (4 * gib)
                + "\nactive_file " + (2 * gib) + "\n");
        assertEquals(48_000_000_000L - 14 * gib, AxiomRunner.linuxAvailableBytes(proc, cg));

        // cgroup v1
        Path proc1 = Files.createDirectories(temp.resolve("proc1/self")).getParent();
        Path cg1 = Files.createDirectories(temp.resolve("cgroup1/memory/docker/xyz"));
        Files.writeString(proc1.resolve("meminfo"), "MemAvailable:   209715200 kB\n");
        Files.writeString(proc1.resolve("self/cgroup"), "9:cpu,cpuacct:/docker/xyz\n5:memory:/docker/xyz\n");
        Files.writeString(cg1.resolve("memory.limit_in_bytes"), (8 * gib) + "\n");
        Files.writeString(cg1.resolve("memory.usage_in_bytes"), (3 * gib) + "\n");
        Files.writeString(cg1.resolve("memory.stat"), "total_inactive_file " + gib + "\ntotal_active_file 0\n");
        assertEquals(6 * gib, AxiomRunner.linuxAvailableBytes(proc1, temp.resolve("cgroup1")));

        // No cgroup limit anywhere: MemAvailable
        Path proc2 = Files.createDirectories(temp.resolve("proc2/self")).getParent();
        Files.writeString(proc2.resolve("meminfo"), "MemAvailable:   1048576 kB\n");
        Files.writeString(proc2.resolve("self/cgroup"), "0::/\n");
        assertEquals(gib, AxiomRunner.linuxAvailableBytes(proc2, Files.createDirectories(temp.resolve("cgroup2"))));

        assertTrue(AxiomRunner.availableMemoryBytes() > 0, "the real machine must report something");
    }

    // ---- fixtures -------------------------------------------------------------------------

    private static List<String> oddNameIds() {
        return List.of(
                "fixture.OddNamesTest#plain",
                "fixture.OddNamesTest#recreate list items when flow emits ",
                "fixture.OddNamesTest#given a, when b, then c",
                "fixture.OddNamesTest#breaks when it ends in a space ");
    }

    private static byte[] oddNamesClass() {
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("plain", true);
        methods.put("recreate list items when flow emits ", true);
        methods.put("given a, when b, then c", true);
        methods.put("breaks when it ends in a space ", false);
        return testClass("fixture/OddNamesTest", JUNIT4_TEST, methods);
    }

    private static void assertOddNamesResult(AxiomRunner.RunSummary s) {
        assertEquals(3, s.passed(), () -> "failures: " + s.failures());
        assertEquals(1, s.failed(), () -> "failures: " + s.failures());
        assertEquals(1, s.failures().size(), s.failures().toString());
        String only = s.failures().get(0);
        assertTrue(only.startsWith("fixture.OddNamesTest#breaks when it ends in a space  -> "), only);
        assertTrue(only.contains("boom"), only);
    }

    /**
     * One-module manifest whose classpath is the generated fixture classes plus this JVM's
     * test classpath, minus Axiom's own agent classes (which are never on a target module's
     * test classpath in real use).
     */
    private static Path fixtureManifest(Path temp, Map<String, byte[]> classes) throws Exception {
        Path classesDir = Files.createDirectories(temp.resolve("classes/test"));
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            Path out = classesDir.resolve(e.getKey() + ".class");
            Files.createDirectories(out.getParent());
            Files.write(out, e.getValue());
        }
        List<String> cp = new ArrayList<>();
        cp.add(classesDir.toString());
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String norm = entry.replace('\\', '/');
            boolean axiomMain = norm.contains("/axiom-boot/")
                    || norm.contains("/axiom-agent/build/classes/java/main")
                    || norm.contains("/axiom-agent/build/resources/main")
                    || norm.contains("/axiom-agent/build/libs/");
            if (!axiomMain && !entry.isBlank()) cp.add(entry);
        }
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(
                manifest,
                ":fixture\ttest\t" + temp + "\t" + String.join(File.pathSeparator, cp) + "\n",
                StandardCharsets.UTF_8);
        return manifest;
    }

    /** Public class with a no-arg constructor and one annotated no-arg method per entry (true = passes). */
    private static byte[] testClass(String internalName, String testAnnotation, Map<String, Boolean> methods) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        defaultConstructor(cw);
        for (Map.Entry<String, Boolean> m : methods.entrySet()) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m.getKey(), "()V", null, null);
            mv.visitAnnotation(testAnnotation, true).visitEnd();
            mv.visitCode();
            if (!m.getValue()) {
                mv.visitTypeInsn(Opcodes.NEW, "java/lang/AssertionError");
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn("boom");
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/AssertionError", "<init>", "(Ljava/lang/Object;)V", false);
                mv.visitInsn(Opcodes.ATHROW);
            } else {
                mv.visitInsn(Opcodes.RETURN);
            }
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** JUnit 4 class whose only test kills its JVM: {@code Runtime.getRuntime().halt(137)}. */
    private static byte[] haltingClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        defaultConstructor(cw);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "halts", "()V", null, null);
        mv.visitAnnotation(JUNIT4_TEST, true).visitEnd();
        mv.visitCode();
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Runtime", "getRuntime", "()Ljava/lang/Runtime;", false);
        mv.visitIntInsn(Opcodes.SIPUSH, 137);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Runtime", "halt", "(I)V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** {@code @ParameterizedTest @ValueSource(ints = {1, 2}) public void accepts(int value) {}} */
    private static byte[] jupiterParameterizedClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        defaultConstructor(cw);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "accepts", "(I)V", null, null);
        mv.visitAnnotation(JUPITER_PARAM_TEST, true).visitEnd();
        AnnotationVisitor src = mv.visitAnnotation("Lorg/junit/jupiter/params/provider/ValueSource;", true);
        AnnotationVisitor ints = src.visitArray("ints");
        ints.visit(null, 1);
        ints.visit(null, 2);
        ints.visitEnd();
        src.visitEnd();
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void defaultConstructor(ClassWriter cw) {
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }
}
