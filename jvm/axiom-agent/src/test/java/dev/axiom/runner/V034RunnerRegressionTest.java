package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Regression suite for the runner side of what the v0.3.3 field evaluation found: the
 * ArchUnit class on the per-PR critical path ran on a worker with the serial collector and a
 * 64 MiB initial heap, failures did not say which path produced them, the isolated-retry
 * budget did not grow with the run, and a lost CI runner left no memory trail in the log.
 */
class V034RunnerRegressionTest {

    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;
    private static final String POLLUTER = "dev.axiom.fixtures.PollutingFixture";
    private static final String VICTIM = "dev.axiom.fixtures.VictimOfPollutionFixture";
    private static final String ALWAYS_FAILS = "dev.axiom.fixtures.V034AlwaysFailsFixture";
    private static final String EXITS = "dev.axiom.fixtures.V034ExitingFixture";
    private static final String SLOW = "dev.axiom.fixtures.SlowFixture";

    // ---- How heavy and normal workers are launched ------------------------------------------

    @Test
    void aHeavyWorkerGetsTheJvmDefaultsForCollectorAndInitialHeap(@TempDir Path temp) {
        WorkerLauncher launcher = new WorkerLauncher();
        AxiomRunner.ModuleClasspath row = row(temp, List.of("-ea", "-Dfile.encoding=UTF-8"));

        List<String> normal = launcher.jvmArgs(row, "2g", 1, WorkerLauncher.Kind.NORMAL);
        assertTrue(normal.contains("-XX:+UseSerialGC"), normal.toString());
        assertTrue(normal.contains("-XX:TieredStopAtLevel=1"), normal.toString());
        assertTrue(normal.contains("-Xms64m"), normal.toString());
        assertTrue(normal.contains("-Xmx2g"), normal.toString());
        assertTrue(normal.contains("-XX:+ExitOnOutOfMemoryError"), normal.toString());

        List<String> heavy = launcher.jvmArgs(row, "4g", 2, WorkerLauncher.Kind.HEAVY);
        assertTrue(heavy.contains("-Xmx4g"), heavy.toString());
        assertFalse(heavy.contains("-XX:+UseSerialGC"), "the heavy worker gets the JVM's own collector, as under Gradle: " + heavy);
        assertTrue(heavy.stream().noneMatch(a -> a.startsWith("-Xms")), "no tiny initial heap: " + heavy);
        assertTrue(heavy.contains("-XX:+ExitOnOutOfMemoryError"), "it still dies at once when out of memory: " + heavy);
        assertTrue(heavy.contains("-ea") && heavy.contains("-Dfile.encoding=UTF-8"), "the task's own arguments stay: " + heavy);

        // The same heap does not make a normal worker heavy, nor the other way round
        assertTrue(launcher.jvmArgs(row, "4g", 3, WorkerLauncher.Kind.NORMAL).contains("-XX:+UseSerialGC"));
        assertFalse(launcher.jvmArgs(row, "512m", 4, WorkerLauncher.Kind.HEAVY).contains("-XX:+UseSerialGC"));
    }

    @Test
    void aCollectorChosenByTheBuildOrTheWorkerJvmArgsIsKept(@TempDir Path temp) {
        WorkerLauncher launcher = new WorkerLauncher();
        AxiomRunner.ModuleClasspath parallel = row(temp, List.of("-ea", "-XX:+UseParallelGC"));
        for (WorkerLauncher.Kind kind : WorkerLauncher.Kind.values()) {
            List<String> args = launcher.jvmArgs(parallel, "2g", 1, kind);
            assertTrue(args.contains("-XX:+UseParallelGC"), kind + ": " + args);
            assertFalse(args.contains("-XX:+UseSerialGC"), kind + ": " + args);
        }

        System.setProperty("axiom.worker.jvmargs", "-XX:+UseZGC");
        try {
            WorkerLauncher withExtra = new WorkerLauncher();
            AxiomRunner.ModuleClasspath plain = row(temp, List.of("-ea"));
            for (WorkerLauncher.Kind kind : WorkerLauncher.Kind.values()) {
                List<String> args = withExtra.jvmArgs(plain, "2g", 1, kind);
                assertEquals("-XX:+UseZGC", args.get(args.size() - 1), kind + ": " + args);
                assertFalse(args.contains("-XX:+UseSerialGC"), kind + ": " + args);
            }
        } finally {
            System.clearProperty("axiom.worker.jvmargs");
        }
    }

    @Test
    void aCollectorInTheWorkerJvmArgsReplacesTheBuildsInsteadOfClashingWithIt(@TempDir Path temp) {
        // Two collectors stop the JVM: "Multiple garbage collectors selected"
        System.setProperty("axiom.worker.jvmargs", "-XX:+UseG1GC");
        try {
            WorkerLauncher launcher = new WorkerLauncher();
            AxiomRunner.ModuleClasspath serial = row(temp, List.of("-ea", "-XX:+UseSerialGC", "-XX:MaxMetaspaceSize=512m"));
            for (WorkerLauncher.Kind kind : WorkerLauncher.Kind.values()) {
                List<String> args = launcher.jvmArgs(serial, "2g", 1, kind);
                assertEquals(1, args.stream().filter(WorkerLauncher::isGcFlag).count(), kind + ": " + args);
                assertTrue(args.contains("-XX:+UseG1GC") && args.contains("-XX:MaxMetaspaceSize=512m"), kind + ": " + args);
            }
        } finally {
            System.clearProperty("axiom.worker.jvmargs");
        }
    }

    @Test
    void aCompilerFlagOfTheBuildOrTheEnvironmentIsKept(@TempDir Path temp) {
        WorkerLauncher launcher = new WorkerLauncher();
        for (String own : List.of("-XX:TieredStopAtLevel=4", "-XX:-TieredCompilation", "-XX:CompilationMode=high-only", "-Xint")) {
            List<String> args = launcher.jvmArgs(row(temp, List.of("-ea", own)), "2g", 1, WorkerLauncher.Kind.NORMAL);
            assertTrue(args.contains(own) && !args.contains("-XX:TieredStopAtLevel=1"), own + ": " + args);
        }
        assertFalse(launcher.jvmArgs(row(temp, List.of("-ea")), "4g", 1, WorkerLauncher.Kind.HEAVY)
                .contains("-XX:TieredStopAtLevel=1"));
        AxiomRunner.EnvOverrides task = new AxiomRunner.EnvOverrides(
                Map.of("JAVA_TOOL_OPTIONS", "-Dx=1 '-XX:TieredStopAtLevel=4' \"-XX:+UseParallelGC\""),
                java.util.Set.of("_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"), false);
        assertEquals(List.of("-Dx=1", "-XX:TieredStopAtLevel=4", "-XX:+UseParallelGC"), WorkerLauncher.environmentOptions(task));
    }

    @Test
    void theFastCompilerDoesNotShrinkTheCodeCacheUnlessTheBuildSizesIt(@TempDir Path temp) {
        // TieredStopAtLevel=1 alone cuts it from 240 MB to 48 MB
        String fast = "-XX:TieredStopAtLevel=1";
        String size = "-XX:ReservedCodeCacheSize=240m";
        WorkerLauncher launcher = new WorkerLauncher();
        List<String> plain = launcher.jvmArgs(row(temp, List.of("-ea")), "2g", 1, WorkerLauncher.Kind.NORMAL);
        assertTrue(plain.contains(fast) && plain.contains(size), plain.toString());
        for (String own : List.of("-XX:ReservedCodeCacheSize=512m", "-Xmaxjitcodesize512m")) {
            List<String> args = launcher.jvmArgs(row(temp, List.of("-ea", own)), "2g", 1, WorkerLauncher.Kind.NORMAL);
            assertTrue(args.contains(own) && args.contains(fast) && !args.contains(size), args.toString());
        }
        // The parts of a code cache are laid out for the build's compilers, and an options file can hold anything
        for (String own : List.of("-XX:TieredStopAtLevel=4", "-XX:NonProfiledCodeHeapSize=100m",
                "-XX:VMOptionsFile=jvm.options", "-XX:Flags=jvm.flags", "@jvm.args")) {
            List<String> args = launcher.jvmArgs(row(temp, List.of("-ea", own)), "2g", 1, WorkerLauncher.Kind.NORMAL);
            assertTrue(args.contains(own) && !args.contains(fast) && !args.contains(size), args.toString());
        }
        assertFalse(launcher.jvmArgs(row(temp, List.of("-ea")), "4g", 1, WorkerLauncher.Kind.HEAVY).contains(size));

        System.setProperty("axiom.worker.jvmargs", "-XX:ReservedCodeCacheSize=128m");
        try {
            List<String> args = new WorkerLauncher().jvmArgs(row(temp, List.of("-ea")), "2g", 1, WorkerLauncher.Kind.NORMAL);
            assertTrue(args.contains("-XX:ReservedCodeCacheSize=128m") && !args.contains(size), args.toString());
        } finally {
            System.clearProperty("axiom.worker.jvmargs");
        }
    }

    @Test
    void onlyFlagsThatPickACollectorCountAsOne() {
        assertTrue(WorkerLauncher.isGcFlag("-XX:+UseShenandoahGC"));
        assertFalse(WorkerLauncher.isGcFlag("-XX:+UseAdaptiveSizePolicyWithSystemGC"), "tunes Parallel GC, picks nothing");
        assertFalse(WorkerLauncher.isGcFlag("-XX:-UseG1GC"));
    }

    @Test
    void anExplicitHeavyHeapIsUsedAsGivenToTheMebibyte() {
        assertEquals("4100m", AxiomRunner.MemoryPlan.of(1, "1g", "4100m", -1L).heavyHeapFor(""));
    }

    // ---- Heavy heap sizing ----------------------------------------------------------------

    @Test
    void theDefaultHeavyHeapGrowsIntoTheRoomTheNormalWorkersLeave() {
        AxiomRunner.MemoryPlan plan = AxiomRunner.MemoryPlan.of(15, "2g", "4g", 40 * GIB);
        assertEquals(2560, plan.normalMb());

        // A PR selection: one ArchUnit class and three chunks of other tests
        AxiomRunner.MemoryPlan roomy = plan.withHeavyRoom(3, 1, 40 * GIB);
        assertEquals("8g", roomy.heavyHeap(), "capped at 8g");
        assertEquals("8g", roomy.heavyHeapFor(""));
        assertEquals(plan.totalMb(), roomy.totalMb(), "the budget does not change");
        assertEquals(plan.normalMb(), roomy.normalMb());

        // Some room, less than the cap: rounded down to 64 MiB
        AxiomRunner.MemoryPlan some = plan.withHeavyRoom(14, 1, 40 * GIB);
        assertEquals("4544m", some.heavyHeap());
        assertTrue(some.heavyPermitsFor(some.heavyHeap()) + 14 * plan.normalMb() <= 40 * 1024, "never past the budget");

        // A full run needs every worker: the heavy heap stays what it was
        assertSame(plan, plan.withHeavyRoom(15, 1, 40 * GIB));
        assertSame(plan, plan.withHeavyRoom(14, 0, 40 * GIB));
        // Unknown memory: nothing grows
        assertSame(plan, plan.withHeavyRoom(1, 1, -1L));

        // Heavy classes that can run at the same time share the room
        assertEquals("6784m", plan.withHeavyRoom(10, 2, 40 * GIB).heavyHeap());
        AxiomRunner.MemoryPlan two = plan.withHeavyRoom(10, 2, 40 * GIB);
        assertTrue(2 * two.heavyPermitsFor(two.heavyHeap()) + 10 * plan.normalMb() <= 40 * 1024);
        // A heavy worker runs G1, whose memory outside the heap grows with it: an eighth of the
        // heap is counted, never less than a normal worker's 512 MiB
        assertEquals(4096 + 512, plan.heavyPermitsFor("4g"));
        assertEquals(8192 + 1024, plan.heavyPermitsFor("8g"));
        assertEquals(1024 + 512, plan.permitsFor("1g"));

        // A module that asks for more than the grown heap still gets what it asks for, within the budget
        assertEquals("12288m", roomy.heavyHeapFor("12g"));
    }

    @Test
    void sizingRecordsWhetherTheHeavyHeapWasAskedFor() {
        try {
            AxiomRunner.sizeWorkers(15, 40 * GIB, null, null, -1L, null);
            assertEquals("true", System.getProperty(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY));
            AxiomRunner.sizeWorkers(15, 40 * GIB, null, null, -1L, "6g");
            assertEquals("false", System.getProperty(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY),
                    "--heavy-heap is used as given");
        } finally {
            System.clearProperty(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY);
        }
    }

    @Test
    void anArchUnitClassGoesToTheHeavyWorkerEvenWhenItsHeapIsNoLarger(@TempDir Path temp) throws Exception {
        // --worker-heap at the heavy heap: the class still gets the heavy worker's collector and
        // its report, as --lane heavy and select --heavy-out promise
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("fixture/ArchRulesTest", allocatingArchUnitClass("fixture/ArchRulesTest"));
        Path manifest = manifest(temp, classes, null);
        Map<String, String> props = new HashMap<>();
        props.put("axiom.worker.xmx", "512m");
        props.put("axiom.worker.heavy.xmx", "512m");
        props.put(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY, "false");
        Captured c = run(props, () -> AxiomRunner.run(manifest, List.of("fixture.ArchRulesTest#allocates", SLOW + "#first"), null, 2));
        assertEquals(0, c.summary.failed(), c.summary.failures().toString());
        assertTrue(c.err.contains("fixture.ArchRulesTest uses ArchUnit: it runs on its own worker with -Xmx512m"), c.err);
        assertTrue(c.summary.notes().stream().anyMatch(n -> n.startsWith("heavy class fixture.ArchRulesTest")), c.summary.notes().toString());
    }

    @Test
    void anArchUnitClassRunsWithTheGrownHeapAndItsCostIsReported(@TempDir Path temp) throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("fixture/ArchRulesTest", allocatingArchUnitClass("fixture/ArchRulesTest"));
        Path manifest = manifest(temp, classes, null);
        List<String> ids = List.of("fixture.ArchRulesTest#allocates", SLOW + "#first");

        Map<String, String> props = new HashMap<>();
        props.put("axiom.worker.xmx", "96m");
        props.put("axiom.worker.heavy.xmx", "512m");
        props.put("axiom.worker.budget.bytes", Long.toString(3 * GIB));
        props.put(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY, "true");
        Captured c = run(props, () -> AxiomRunner.run(manifest, ids, null, 2));
        AxiomRunner.RunSummary s = c.summary;
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(2, s.passed());
        // 3 GiB budget, one normal worker of 96m + 512m: the rest goes to the ArchUnit class
        String expectedHeap = ((3 * 1024 - 608 - 512) / 64 * 64) + "m";
        assertTrue(c.err.contains("fixture.ArchRulesTest uses ArchUnit: it runs on its own worker with -Xmx" + expectedHeap), c.err);

        String line = s.notes().stream().filter(n -> n.startsWith(ForkedRun.HEAVY_CLASS)).findFirst().orElse(null);
        assertNotNull(line, s.notes().toString());
        assertTrue(line.startsWith("heavy class fixture.ArchRulesTest (:fixture, -Xmx" + expectedHeap + "): "), line);
        assertTrue(line.contains(" s wall, GC ") && line.contains("collections"), line);
        assertTrue(line.contains("peak heap"), "the heavy worker measures its peak heap: " + line);
        assertTrue(line.endsWith("no duration recorded at snapshot time"), line);
        // `axiom run` prints it next to the summary (AxiomMain.runDirect); the run itself only reports it
        assertTrue(line.startsWith(AxiomRunner.HEAVY_CLASS_NOTE), line);

        // Asked for explicitly: used as given
        props.put(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY, "false");
        Captured fixed = run(props, () -> AxiomRunner.run(manifest, ids, null, 2));
        assertTrue(fixed.err.contains("it runs on its own worker with -Xmx512m"), fixed.err);
    }

    @Test
    void theHeavyClassLineSaysWhatTheGoldenRecorded() {
        ForkedRun.HeavyRun ran = new ForkedRun.HeavyRun(":app", "com.x.ArchTest", "4g", 300_000L,
                new ForkedRun.ClassStats(299_000L, 180_000L, 412L, (long) (3.9 * GIB), 4 * GIB), 95_000_000L);
        assertEquals("heavy class com.x.ArchTest (:app, -Xmx4g): 300.0 s wall, GC 180.0 s (60%) in 412 collections,"
                + " peak heap 3.90 of 4.00 GiB; recorded at snapshot time: 95.0 s", ForkedRun.describe(ran));

        ForkedRun.HeavyRun died = new ForkedRun.HeavyRun(":app", "com.x.ArchTest", "4g", 12_340L, null, -1L);
        assertEquals("heavy class com.x.ArchTest (:app, -Xmx4g): worker died after 12.3 s; no duration recorded at snapshot time",
                ForkedRun.describe(died));
    }

    // ---- Reply protocol --------------------------------------------------------------------

    @Test
    void repliesWithAndWithoutTheStatsColumnAreRead() {
        String failures = AxiomWorkerMain.b64("a.T#x -> boom");
        String notes = AxiomWorkerMain.b64("a note");
        String v033 = "a.T\t1\t1\t" + failures + "\t" + notes;
        String v034 = "b.T\t2\t0\t\t\t" + AxiomWorkerMain.stats(1500L, 300L, 12L, 900L * MIB, 4 * GIB);
        String oldest = "c.T\t3\t0";
        String future = "d.T\t1\t0\t\t\twallMs=5,gcMs=1,gcCount=1,maxHeap=10,newKey=7,badValue=x\tanother column";
        List<ForkedRun.ClassOutcome> parsed = ForkedRun.parseReply(AxiomWorkerMain.b64(String.join("\n", v033, v034, oldest, future)));
        assertEquals(4, parsed.size());

        ForkedRun.ClassOutcome a = parsed.get(0);
        assertEquals(List.of("a.T#x -> boom"), a.failures());
        assertEquals(List.of("a note"), a.notes());
        assertNull(a.stats(), "a reply of an older worker has no stats");

        ForkedRun.ClassStats b = parsed.get(1).stats();
        assertEquals(new ForkedRun.ClassStats(1500L, 300L, 12L, 900L * MIB, 4 * GIB), b);
        assertEquals(3, parsed.get(2).passed());
        assertNull(parsed.get(2).stats());
        assertEquals(new ForkedRun.ClassStats(5L, 1L, 1L, -1L, 10L), parsed.get(3).stats(), "unknown keys and values are skipped");

        // A normal worker is not asked for the peak, and says nothing about it
        assertFalse(AxiomWorkerMain.stats(1L, 0L, 0L, -1L, 10L).contains("peakHeap"));
    }

    // ---- Failure tags ----------------------------------------------------------------------

    @Test
    void aFailureOfAClassThatRanAloneSaysSo(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp, Map.of(), null);
        AxiomRunner.RunSummary s = forked(() -> AxiomRunner.run(manifest, List.of(ALWAYS_FAILS + "#isBroken"), null, 1)).summary;
        assertEquals(1, s.failed(), s.failures().toString());
        String f = s.failures().get(0);
        assertTrue(f.startsWith(ALWAYS_FAILS + "#isBroken -> [failed alone] "), f);
        assertTrue(f.contains("broken on purpose"), "the message is still there: " + f);
        assertTrue(s.notes().contains(ForkedRun.FAILURES_BY_PATH + "1 [failed alone]"), s.notes().toString());
    }

    @Test
    void aClassThatFailsInASharedJvmAndAgainAloneSaysBoth(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp, Map.of(), null);
        AxiomRunner.RunSummary s = forked(() -> AxiomRunner.run(manifest, List.of(
                POLLUTER + "#leavesStateBehind", ALWAYS_FAILS + "#isBroken", ALWAYS_FAILS + "#passes"), null, 1)).summary;
        assertEquals(1, s.failed(), s.failures().toString());
        assertEquals(2, s.passed());
        String f = s.failures().get(0);
        assertTrue(f.startsWith(ALWAYS_FAILS + "#isBroken -> [failed in a shared JVM and again alone] "), f);
        assertTrue(f.contains("broken on purpose"), f);
        assertTrue(s.notes().contains(ForkedRun.FAILURES_BY_PATH + "1 [failed in a shared JVM and again alone]"),
                s.notes().toString());
    }

    @Test
    void aClassThatWasNotRunAgainAloneSaysWhy(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp, Map.of(), null);
        List<String> ids = List.of(
                POLLUTER + "#leavesStateBehind", VICTIM + "#needsACleanJvm", ALWAYS_FAILS + "#isBroken");

        // Retries switched off
        Captured off = withProperty("axiom.runner.isolated.retries", "0", () -> AxiomRunner.run(manifest, ids, null, 1));
        assertEquals(2, off.summary.failed(), off.summary.failures().toString());
        for (String f : off.summary.failures()) {
            assertTrue(f.contains(" -> [failed in a shared JVM; not retried: isolated retries are off] "), f);
        }
        assertTrue(off.summary.notes().stream().noneMatch(n -> n.contains("budget")), off.summary.notes().toString());

        // A budget of one: the first failing class is run again alone, the second is not
        Captured one = withProperty("axiom.runner.isolated.retries", "1", () -> AxiomRunner.run(manifest, ids, null, 1));
        AxiomRunner.RunSummary s = one.summary;
        long notRetried = s.failures().stream()
                .filter(f -> f.contains(" -> [failed in a shared JVM; not retried: isolated-retry budget used up] ")).count();
        assertEquals(1, notRetried, s.failures().toString());
        String note = s.notes().stream().filter(n -> n.contains("isolated-retry budget of 1 was used up")).findFirst().orElse("");
        assertTrue(note.startsWith("1 class(es) failed in a JVM that had run other classes first") && note.contains("--isolated-retries"),
                s.notes().toString());
        assertTrue(s.notes().stream().anyMatch(n -> n.startsWith(ForkedRun.FAILURES_BY_PATH)
                && n.contains("1 [failed in a shared JVM; not retried: isolated-retry budget used up]")), s.notes().toString());
    }

    @Test
    void aClassThatKillsEveryWorkerItRunsOnSaysTheWorkerDied(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp, Map.of(), null);
        Map<String, String> props = new HashMap<>();
        props.put("axiom.worker.xmx", "96m");
        props.put("axiom.worker.heavy.xmx", "128m");
        Captured c = run(props, () -> AxiomRunner.run(manifest, List.of(EXITS + "#exitsTheJvm"), null, 1));
        AxiomRunner.RunSummary s = c.summary;
        assertEquals(1, s.failed(), s.failures().toString());
        String f = s.failures().get(0);
        assertTrue(f.startsWith(":fixture -> [worker died] forked worker terminated unexpectedly on " + EXITS), f);
        assertTrue(f.contains("exit code 7"), f);
        assertTrue(s.notes().contains(ForkedRun.FAILURES_BY_PATH + "1 [worker died]"), s.notes().toString());
        assertTrue(s.notes().stream().anyMatch(n -> n.startsWith("heavy class " + EXITS + " (:fixture, -Xmx128m): worker died after")),
                s.notes().toString());
    }

    @Test
    void testsWhoseWorkerJvmCannotStartSayTheyDidNotRun(@TempDir Path temp) throws Exception {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of("-Xss1k"), List.of(), 0L, null);
        Path manifest = manifest(temp, Map.of(), launch);
        AxiomRunner.RunSummary s = forked(() -> AxiomRunner.run(manifest, List.of(ALWAYS_FAILS + "#passes"), null, 1)).summary;
        assertEquals(1, s.failed(), s.failures().toString());
        String f = s.failures().get(0);
        assertTrue(f.startsWith(":fixture -> [did not run: worker JVM could not start] 1 tests of " + ALWAYS_FAILS + " did not run: "), f);
    }

    /** Fails without the fix: the runner waited for the end of a line that the worker ended with "|". */
    @Test
    void aTaskThatSetsTheLineSeparatorDoesNotHangTheRun(@TempDir Path temp) throws Exception {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of("-Dline.separator=|"), List.of(), 0L, null);
        Path manifest = manifest(temp, Map.of(), launch);
        AxiomRunner.RunSummary s = assertTimeoutPreemptively(Duration.ofSeconds(60),
                () -> forked(() -> AxiomRunner.run(manifest, List.of(ALWAYS_FAILS + "#passes"), null, 1)).summary);
        assertEquals(1, s.passed(), s.failures().toString());
    }

    @Test
    void aTagGoesAfterTheIdAndBeforeTheMessage() {
        assertEquals("a.T#x -> [failed alone] boom -> deeper", ForkedRun.tagged(ForkedRun.FAILED_ALONE, "a.T#x -> boom -> deeper"));
        assertEquals("[no result from worker] something odd", ForkedRun.tagged(ForkedRun.NO_RESULT, "something odd"));
        assertEquals("a.T -> [no result from worker] the worker returned no result for 2 requested test(s)",
                ForkedRun.tagged(ForkedRun.NO_RESULT, "a.T -> the worker returned no result for 2 requested test(s)"));
        assertEquals("[did not run: no manifest row]", "[" + ForkedRun.DID_NOT_RUN_NO_ROW + "]");
    }

    // ---- Isolated-retry budget -------------------------------------------------------------

    @Test
    void theIsolatedRetryBudgetGrowsWithTheRun() {
        assertEquals(20, ForkedRun.isolatedRetryBudget(0, null));
        assertEquals(20, ForkedRun.isolatedRetryBudget(500, null));
        assertEquals(40, ForkedRun.isolatedRetryBudget(1_000, null));
        assertEquals(200, ForkedRun.isolatedRetryBudget(5_000, ""));
        // An explicit value wins, also when it is smaller
        assertEquals(3, ForkedRun.isolatedRetryBudget(5_000, "3"));
        assertEquals(0, ForkedRun.isolatedRetryBudget(5_000, "0"));
        assertEquals(500, ForkedRun.isolatedRetryBudget(10, " 500 "));
        assertEquals(0, ForkedRun.isolatedRetryBudget(10, "-5"));
        assertEquals(200, ForkedRun.isolatedRetryBudget(5_000, "lots"), "not a number: the default");
    }

    // ---- Periodic memory line --------------------------------------------------------------

    @Test
    void theMemoryLogIntervalIsReadFromItsProperty() {
        assertEquals(30_000L, ForkedRun.Governor.memoryLogIntervalMs(null));
        assertEquals(30_000L, ForkedRun.Governor.memoryLogIntervalMs(" "));
        assertEquals(30_000L, ForkedRun.Governor.memoryLogIntervalMs("often"));
        assertEquals(0L, ForkedRun.Governor.memoryLogIntervalMs("0"));
        assertEquals(0L, ForkedRun.Governor.memoryLogIntervalMs("-3"));
        assertEquals(5_000L, ForkedRun.Governor.memoryLogIntervalMs("5"));
        assertEquals(500L, ForkedRun.Governor.memoryLogIntervalMs("0.5"));

        assertEquals("[axiom-runner] memory at 120 s: 12.5 GiB available, worker JVMs alive: 9 normal + 1 heavy,"
                        + " withheld: 5120 MiB (2 worker(s))",
                ForkedRun.Governor.memoryLine(120L, 12L * GIB + GIB / 2L, 9, 1, 5120, 2560));
        assertTrue(ForkedRun.Governor.memoryLine(1L, -1L, 0, 0, 0, 2560).contains("unknown available"));
    }

    @Test
    void theGovernorWritesAMemoryLineWhileTestsRun(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp, Map.of(), null);
        List<String> ids = List.of(SLOW + "#first", SLOW + "#second", SLOW + "#third");
        RunnerTestHooks.memoryProbe(() -> 64L * GIB);
        try {
            Captured on = withProperty("axiom.runner.memory.log.seconds", "0.3", () -> AxiomRunner.run(manifest, ids, null, 1));
            assertEquals(0, on.summary.failed(), on.summary.failures().toString());
            assertTrue(on.err.contains("[axiom-runner] memory at ") && on.err.contains("64.0 GiB available, worker JVMs alive: 1 normal + 0 heavy"),
                    on.err);

            Captured off = withProperty("axiom.runner.memory.log.seconds", "0", () -> AxiomRunner.run(manifest, ids, null, 1));
            assertFalse(off.err.contains("[axiom-runner] memory at "), off.err);
        } finally {
            RunnerTestHooks.memoryProbe(null);
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    interface RunBody {
        AxiomRunner.RunSummary run() throws Exception;
    }

    record Captured(AxiomRunner.RunSummary summary, String out, String err) {}

    static Captured forked(RunBody body) throws Exception {
        return run(Map.of(), body);
    }

    static Captured withProperty(String key, String value, RunBody body) throws Exception {
        return run(Map.of(key, value), body);
    }

    /** Runs {@code body} on forked workers with the given system properties, capturing stdout and stderr. */
    private static Captured run(Map<String, String> props, RunBody body) throws Exception {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Map<String, String> all = new HashMap<>(props);
        all.put("axiom.runner.forked", "true");
        Map<String, String> previous = new HashMap<>();
        for (Map.Entry<String, String> e : all.entrySet()) {
            previous.put(e.getKey(), System.getProperty(e.getKey()));
            System.setProperty(e.getKey(), e.getValue());
        }
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            AxiomRunner.RunSummary s = assertTimeoutPreemptively(Duration.ofSeconds(120), body::run);
            return new Captured(s, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
            for (Map.Entry<String, String> e : previous.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    private static AxiomRunner.ModuleClasspath row(Path dir, List<String> jvmArgs) {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(dir, null, jvmArgs, List.of(), 0L, null);
        return new AxiomRunner.ModuleClasspath(":m", "test", dir, List.of(), List.of(), Map.of(), "", launch, ":m");
    }

    /** One-row manifest over the given generated classes and this JVM's test classpath, minus Axiom's own classes. */
    static Path manifest(Path temp, Map<String, byte[]> classes, AxiomRunner.Launch launch) throws Exception {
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
        Files.writeString(manifest, ":fixture\ttest\t" + temp + "\t" + String.join(File.pathSeparator, cp) + "\t\t\t"
                + (launch == null ? "" : launch.encode()) + "\n", StandardCharsets.UTF_8);
        return manifest;
    }

    /** A JUnit 4 class that names an ArchUnit type, as {@code @AnalyzeClasses} does, and allocates 150 MB in its test. */
    static byte[] allocatingArchUnitClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        cw.visitAnnotation("Lcom/tngtech/archunit/junit/AnalyzeClasses;", false).visitEnd();
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "allocates", "()V", null, null);
        mv.visitAnnotation("Lorg/junit/Test;", true).visitEnd();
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
}
