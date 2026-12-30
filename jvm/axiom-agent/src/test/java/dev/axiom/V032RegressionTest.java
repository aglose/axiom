package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Regression suite for what the v0.3.1 field trial still found: JUnit 4 tests whose display
 * name is not their Java method name, classes that need more heap than a normal worker has,
 * and memory headroom next to Gradle daemons.
 */
class V032RegressionTest {

    private static final String PARAMS = "dev.axiom.fixtures.JUnitParamsFixture";
    private static final String UNSTABLE = "dev.axiom.fixtures.UnstableNameFixture";

    // ---- JUnit 4 display names ------------------------------------------------------------

    @Test
    void junitParamsTestsWithACustomDisplayNameAreMatched(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        // Ids exactly as AxiomJUnit4Bridge records them: Description.getClassName()#getMethodName()
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                PARAMS + "#sum of 1 and 2 is 3",
                PARAMS + "#sum of 2 and 3 is 5"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(2, s.passed());

        // JUnitParams 1.0.x names: "[index] params (method)"
        AxiomRunner.RunSummary old = AxiomRunner.run(manifest, List.of(
                PARAMS + "#[0] 1, 1, 2 (oldDefaultNameFormat)",
                PARAMS + "#[1] 2, 2, 5 (oldDefaultNameFormat)"), null, 1);
        assertEquals(1, old.passed(), old.failures().toString());
        assertEquals(1, old.failed(), old.failures().toString());
        assertTrue(old.failures().get(0).startsWith(PARAMS + "#[1] 2, 2, 5 (oldDefaultNameFormat) -> "),
                old.failures().toString());

        // A custom name that no longer exists is checked by the rest of its class (see V033RegressionTest)
        AxiomRunner.RunSummary stale = AxiomRunner.run(manifest, List.of(PARAMS + "#sum of 9 and 9 is 18"), null, 1);
        assertEquals(1, stale.failed(), "the fixture has rows that fail, and one of them may be what the name stood for");
        assertFalse(stale.failures().get(0).contains("No tests found matching"), stale.failures().toString());
    }

    @Test
    void parameterizedNamesThatChangeFromRunToRunFallBackToTheMethod(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        // Recorded in an earlier JVM: the identity hash in the name is different now
        AxiomRunner.RunSummary ok = AxiomRunner.run(manifest, List.of(
                UNSTABLE + "#holdsAValue[java.lang.Object@1b2c3d]"), null, 1);
        assertEquals(0, ok.failed(), ok.failures().toString());
        assertEquals(1, ok.passed());

        // The renamed rows cannot be told apart, so a failing row fails every id of that method
        AxiomRunner.RunSummary bad = AxiomRunner.run(manifest, List.of(
                UNSTABLE + "#failsForTheSecondRow[java.lang.Object@1b2c3d]"), null, 1);
        assertEquals(1, bad.failed(), "a failure in any row of the method must be reported");
        assertEquals(0, bad.passed());
    }

    @Test
    void gradleFilterSelectsTheWholeClassWhenATestNameIsNotAMethod(@TempDir Path temp) throws Exception {
        Map<String, AxiomRunner.ClassLocation> index =
                AxiomRunner.indexTestClasses(AxiomRunner.readManifest(fixtureManifest(temp)));
        Set<String> toRun = new TreeSet<>(List.of(
                PARAMS + "#plain",
                PARAMS + "#adds(1, 2, 3) [0]",
                PARAMS + "#sum of 1 and 2 is 3",
                PARAMS + "#sum of 2 and 3 is 5",
                PARAMS + "#[0] 1, 1, 2 (oldDefaultNameFormat)",
                "com.elsewhere.UnknownTest#anything"));
        AxiomMain.GradleFilter filter = AxiomMain.buildGradleFilter(
                new AxiomMain.SelectionResult(Set.of(), toRun, Set.of(), Map.of(), toRun.size()), index);

        // Gradle is offered the Java method `addsWithCustomName`; a pattern made from the display
        // name would match nothing, and with failOnNoMatchingTests=false the test would be dropped.
        assertTrue(filter.lines().contains(":fixture\t" + PARAMS), filter.lines().toString());
        assertFalse(filter.lines().toString().contains("sum of"), filter.lines().toString());
        assertFalse(filter.lines().toString().contains("oldDefaultNameFormat"), filter.lines().toString());
        assertEquals(3, filter.wholeClassTests());
        // Names that are methods keep their own, narrower line
        assertTrue(filter.lines().contains(":fixture\t" + PARAMS + "#plain"));
        assertTrue(filter.lines().contains(":fixture\t" + PARAMS + "#adds(1, 2, 3) [0]"));
        assertTrue(filter.lines().contains("com.elsewhere.UnknownTest#anything"), "unknown classes pass through");
        assertEquals(1, filter.testTasks());
    }

    @Test
    void aClassIsMarkedWholeOnlyWhenNoTestOfItIsLeftOut(@TempDir Path temp) throws Exception {
        Map<String, AxiomRunner.ClassLocation> index =
                AxiomRunner.indexTestClasses(AxiomRunner.readManifest(fixtureManifest(temp)));
        Set<String> toRun = new TreeSet<>(List.of(PARAMS + "#plain", PARAMS + "#adds(1, 2, 3) [0]"));
        String marker = "#whole\t:fixture\t" + PARAMS;
        for (var skipped : Map.of(
                "com.elsewhere.UnknownTest#anything", true,
                PARAMS + "#adds(2, 3, 5) [1]", false,
                PARAMS + "$Rounding#half", false,
                "[engine:junit-jupiter]/[class:" + PARAMS + "]/[method:other()]", false).entrySet()) {
            var lines = AxiomMain.buildGradleFilter(new AxiomMain.SelectionResult(
                    Set.of(), toRun, Set.of(skipped.getKey()), Map.of(), toRun.size() + 1), index).lines();
            assertEquals(skipped.getValue(), lines.contains(marker), lines.toString());
            // Which results to expect does not depend on it
            assertTrue(lines.containsAll(List.of(":fixture\t" + PARAMS + "#plain", ":fixture\t" + PARAMS + "#adds(1, 2, 3) [0]")));
        }
        // One pattern cannot be made fewer
        var one = AxiomMain.buildGradleFilter(new AxiomMain.SelectionResult(
                Set.of(), Set.of(PARAMS + "#plain"), Set.of(), Map.of(), 1), index).lines();
        assertEquals(List.of(":fixture\t" + PARAMS + "#plain"), one);
    }

    // ---- Heavy classes --------------------------------------------------------------------

    @Test
    void aClassThatRunsOutOfMemoryIsRetriedAloneWithTheHeavyHeap(@TempDir Path temp) throws Exception {
        Map<String, Boolean> good = new LinkedHashMap<>();
        good.put("passes", true);
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/GoodNeighbourTest", V032Fixtures.testClass("fixture/GoodNeighbourTest", good),
                "fixture/NeedsBigHeapTest", V032Fixtures.allocatingClass("fixture/NeedsBigHeapTest", false)));
        String err = withWorkerHeaps("96m", "512m", () -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                    "fixture.NeedsBigHeapTest#allocates",
                    "fixture.GoodNeighbourTest#passes"), null, 2);
            assertEquals(0, s.failed(), () -> "an out-of-memory worker is not a test failure: " + s.failures());
            assertEquals(2, s.passed());
        });
        assertTrue(err.contains("exit code 3: out of memory with -Xmx96m"), err);
        assertTrue(err.contains("fixture.NeedsBigHeapTest") && err.contains("-Xmx512m"), err);
    }

    @Test
    void anArchUnitClassGetsTheHeavyHeapWithoutKillingAWorkerFirst(@TempDir Path temp) throws Exception {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        classes.put("fixture/ArchRulesTest", V032Fixtures.allocatingClass("fixture/ArchRulesTest", true));
        Map<String, Boolean> good = new LinkedHashMap<>();
        good.put("passes", true);
        List<String> ids = new ArrayList<>(List.of("fixture.ArchRulesTest#allocates"));
        for (int i = 0; i < 4; i++) {
            classes.put("fixture/Plain" + i + "Test", V032Fixtures.testClass("fixture/Plain" + i + "Test", good));
            ids.add("fixture.Plain" + i + "Test#passes");
        }
        Path manifest = fixtureManifest(temp, classes);
        // Two workers of 96m (+512m outside the heap) leave no room for a 512m heap next to
        // them: the normal worker has to stop while the heavy class runs.
        String err = withWorkerHeaps("96m", "512m", () -> assertTimeoutPreemptively(Duration.ofSeconds(120), () -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 2);
            assertEquals(0, s.failed(), s.failures().toString());
            assertEquals(5, s.passed());
        }));
        assertTrue(err.contains("fixture.ArchRulesTest uses ArchUnit"), err);
        assertFalse(err.contains("Worker JVM died"), "no worker may die first: " + err);
    }

    @Test
    void aClassThatKillsEvenTheHeavyWorkerFailsWithTheReason(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp, Map.of(
                "fixture/NeedsHugeHeapTest", V032Fixtures.allocatingClass("fixture/NeedsHugeHeapTest", false)));
        withWorkerHeaps("64m", "96m", () -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of("fixture.NeedsHugeHeapTest#allocates"), null, 2);
            assertEquals(1, s.failed(), s.failures().toString());
            String f = s.failures().get(0);
            assertTrue(f.contains("terminated unexpectedly on fixture.NeedsHugeHeapTest"), f);
            assertTrue(f.contains("out of memory with -Xmx96m") && f.contains("--heavy-heap"), f);
        });
    }

    // ---- Memory headroom ------------------------------------------------------------------

    @Test
    void sizingKeepsAReserveFreeForDaemonsItDoesNotControl() {
        long gib = 1024L * 1024L * 1024L;
        long home = (long) (17.6 * gib); // what the 48 GB trial runner had left next to Gradle's daemons

        AxiomRunner.WorkerSizing sized = AxiomRunner.sizeWorkers(15, home, null, null);
        assertEquals(9, sized.workers(), "15% of 17.6 GiB stays free: 9 workers of 1g + 512m fit in the rest");
        assertEquals("1g", sized.heap());
        assertEquals("4g", sized.heavyHeap());
        assertTrue(sized.budgetBytes() <= home - 2 * gib, "at least 2 GiB is never handed out");
        assertTrue(sized.reason().contains("kept free"), sized.reason());

        assertEquals(2 * gib, AxiomRunner.defaultMemoryReserve(8 * gib), "never less than 2 GiB");
        assertEquals(6 * gib, AxiomRunner.defaultMemoryReserve(40 * gib), "15% on larger machines");
        assertEquals(gib, AxiomRunner.defaultMemoryReserve(2 * gib), "never more than half");

        // --memory-reserve is used as given, including 0
        assertEquals(11, AxiomRunner.sizeWorkers(15, home, null, null, 0L, null).workers());
        assertEquals(6, AxiomRunner.sizeWorkers(15, home, null, null, 8 * gib, null).workers());

        // The heavy heap is capped to what the budget can hold at all, unless it was asked for
        AxiomRunner.WorkerSizing small = AxiomRunner.sizeWorkers(4, 4 * gib, null, null);
        assertEquals(1, small.workers());
        assertEquals("1536m", small.heavyHeap());
        assertEquals("8g", AxiomRunner.sizeWorkers(4, 4 * gib, null, null, -1L, "8g").heavyHeap());
    }

    @Test
    void theManifestCarriesTheGradleTestTaskHeap(@TempDir Path temp) throws Exception {
        Path dir = Files.createDirectories(temp.resolve("classes/test"));
        Path manifest = temp.resolve("m.tsv");
        Files.writeString(manifest,
                ":app\ttestDebugUnitTest\t" + temp + "\t" + dir + "\t\t6g\n"
                        + ":lib\ttestDebugUnitTest\t" + temp + "\t" + dir + "\n",
                StandardCharsets.UTF_8);
        Map<String, AxiomRunner.ModuleClasspath> read = AxiomRunner.readManifest(manifest);
        assertEquals("6g", read.get(":app").maxHeap());
        assertEquals("", read.get(":lib").maxHeap(), "manifests written by older exports still load");
        assertTrue(read.get(":app").systemProperties().isEmpty());
    }

    /** Runs {@code body} forked with the given worker heaps and returns what was written to stderr. */
    private static String withWorkerHeaps(String heap, String heavyHeap, ThrowingRunnable body) throws Exception {
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setProperty("axiom.runner.forked", "true");
        System.setProperty("axiom.worker.xmx", heap);
        System.setProperty("axiom.worker.heavy.xmx", heavyHeap);
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            body.run();
        } finally {
            System.setErr(originalErr);
            System.clearProperty("axiom.runner.forked");
            System.clearProperty("axiom.worker.xmx");
            System.clearProperty("axiom.worker.heavy.xmx");
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---- fixtures -------------------------------------------------------------------------

    static Path fixtureManifest(Path temp) throws Exception {
        return fixtureManifest(temp, Map.of());
    }

    /** One-module manifest over the given classes and this JVM's test classpath, minus Axiom's own agent classes. */
    static Path fixtureManifest(Path temp, Map<String, byte[]> classes) throws Exception {
        List<String> cp = new ArrayList<>();
        Path classesDir = Files.createDirectories(temp.resolve("classes/test"));
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            Path out = classesDir.resolve(e.getKey() + ".class");
            Files.createDirectories(out.getParent());
            Files.write(out, e.getValue());
        }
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

    /** Generated JUnit 4 classes. */
    static final class V032Fixtures {
        private static final String JUNIT4_TEST = "Lorg/junit/Test;";

        private V032Fixtures() {}

        /** Public class with one annotated no-arg method per entry (true = passes, false = throws). */
        static byte[] testClass(String internalName, Map<String, Boolean> methods) {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
            defaultConstructor(cw);
            for (Map.Entry<String, Boolean> m : methods.entrySet()) {
                MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, m.getKey(), "()V", null, null);
                mv.visitAnnotation(JUNIT4_TEST, true).visitEnd();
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

        /**
         * JUnit 4 class whose only test allocates 150 MB at once. With {@code archUnit} its
         * constant pool also names an ArchUnit type, as a class with {@code @AnalyzeClasses} does.
         */
        static byte[] allocatingClass(String internalName, boolean archUnit) {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
            if (archUnit) {
                cw.visitAnnotation("Lcom/tngtech/archunit/junit/AnalyzeClasses;", false).visitEnd();
            }
            defaultConstructor(cw);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "allocates", "()V", null, null);
            mv.visitAnnotation(JUNIT4_TEST, true).visitEnd();
            mv.visitCode();
            mv.visitLdcInsn(150 * 1024 * 1024);
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_BYTE);
            mv.visitInsn(Opcodes.POP);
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
}
