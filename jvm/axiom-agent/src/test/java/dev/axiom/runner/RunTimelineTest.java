package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A run says when things happened, so two schedules of the same tests can be compared: one job
 * that runs everything ends with its slowest heavy class, however early a failure was known.
 */
class RunTimelineTest {

    private static final String ALWAYS_FAILS = "dev.axiom.fixtures.V034AlwaysFailsFixture";
    private static final String SLOW = "dev.axiom.fixtures.SlowFixture";
    private static final String FAST = "dev.axiom.fixtures.FastLaneFixture";

    @Test
    void aFailureIsPrintedWhenItIsFinalAndTheRunSaysWhenThatWas(@TempDir Path temp) throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        V034RunnerRegressionTest.Captured c = V034RunnerRegressionTest.forked(
                () -> AxiomRunner.run(manifest, List.of(ALWAYS_FAILS + "#isBroken", SLOW + "#first"), null, 1));

        RunTimeline.Snapshot t = c.summary().timeline();
        assertNotNull(t);
        assertEquals(1, c.summary().failed(), c.summary().failures().toString());
        assertTrue(t.firstFailureMs() >= 0L, "the failure has a time: " + t);
        assertTrue(t.firstFailureMs() <= c.summary().execMs(), t.toString());
        assertTrue(t.normalDoneMs() >= 0L && t.normalDoneMs() <= c.summary().execMs(), t.toString());
        assertEquals(-1L, t.heavyDoneMs(), "no heavy class in this run");
        assertTrue(t.normalJvms() >= 1 && t.heavyJvms() == 0, t.toString());
        assertTrue(t.jvmAliveMs() > 0L, t.toString());

        String early = c.err().lines().filter(l -> l.startsWith("[axiom-runner] FAIL at ")).findFirst().orElse(null);
        assertNotNull(early, c.err());
        assertTrue(early.contains(ALWAYS_FAILS + "#isBroken"), early);
        assertTrue(t.describe().startsWith("first failure at "), t.describe());
    }

    @Test
    void aRunWithAHeavyClassSaysWhenEachKindOfWorkerWasDone(@TempDir Path temp) throws Exception {
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("fixture/ArchRulesTest", V034RunnerRegressionTest.allocatingArchUnitClass("fixture/ArchRulesTest"));
        Path manifest = V034RunnerRegressionTest.manifest(temp, classes, null);
        V034RunnerRegressionTest.Captured c = V034RunnerRegressionTest.withProperty("axiom.worker.heavy.xmx", "512m",
                () -> AxiomRunner.run(manifest, List.of("fixture.ArchRulesTest#allocates", SLOW + "#first"), null, 2));

        RunTimeline.Snapshot t = c.summary().timeline();
        assertEquals(0, c.summary().failed(), c.summary().failures().toString());
        assertEquals(-1L, t.firstFailureMs());
        assertTrue(t.normalDoneMs() >= 0L, t.toString());
        assertTrue(t.heavyDoneMs() >= 0L, t.toString());
        assertEquals(1, t.heavyJvms(), t.toString());
        assertTrue(t.normalJvms() >= 1, t.toString());
        assertFalse(c.err().contains("FAIL at"), c.err());
        assertTrue(t.describe().matches(
                "no failure \\| normal workers done at [0-9.]+ s \\| heavy classes done at [0-9.]+ s"
                        + " \\| worker JVMs: \\d+ normal \\+ 1 heavy, [0-9.]+ s alive(, [0-9.]+ s CPU)?"), t.describe());
    }

    @Test
    void withOneWorkerTheHeavyClassRunsAfterTheOtherTests(@TempDir Path temp) throws Exception {
        // Nothing can run next to the heavy class then, and the run takes as long in either
        // order: the other tests are most of the results, so they must not wait behind it
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("fixture/ArchRulesTest", V034RunnerRegressionTest.allocatingArchUnitClass("fixture/ArchRulesTest"));
        Path manifest = V034RunnerRegressionTest.manifest(temp, classes, null);
        V034RunnerRegressionTest.Captured c = V034RunnerRegressionTest.withProperty("axiom.worker.heavy.xmx", "512m",
                () -> AxiomRunner.run(manifest, List.of(
                        "fixture.ArchRulesTest#allocates", ALWAYS_FAILS + "#isBroken", SLOW + "#first"), null, 1));

        RunTimeline.Snapshot t = c.summary().timeline();
        assertEquals(2, c.summary().passed(), c.summary().failures().toString());
        assertEquals(1, c.summary().failed(), c.summary().failures().toString());
        assertTrue(t.normalDoneMs() >= 0L && t.heavyDoneMs() >= 0L, t.toString());
        assertTrue(t.normalDoneMs() <= t.heavyDoneMs(), "the other tests were done first: " + t);
        assertTrue(t.firstFailureMs() <= t.normalDoneMs(), "and their failure was known before the heavy class ran: " + t);
        assertEquals(1, t.heavyJvms(), t.toString());
    }

    @Test
    void aHeavyClassWhoseMemoryLeavesNoRoomForANormalWorkerRunsAfterTheOtherTests(@TempDir Path temp) throws Exception {
        // Two worker threads, but the heavy heap and one normal worker do not fit in the plan
        // together: the normal workers would wait for the heavy class, so they go first
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("fixture/ArchRulesTest", V034RunnerRegressionTest.allocatingArchUnitClass("fixture/ArchRulesTest"));
        Path manifest = V034RunnerRegressionTest.manifest(temp, classes, null);
        Properties saved = (Properties) System.getProperties().clone();
        V034RunnerRegressionTest.Captured c;
        try {
            // Previous CLI runs can leave a machine-sized budget. This fixture requires
            // the minimum budget derived from the two explicit heaps.
            System.clearProperty("axiom.worker.budget.bytes");
            System.setProperty("axiom.worker.xmx", "96m");
            System.setProperty(AxiomRunner.MemoryPlan.HEAVY_AUTO_PROPERTY, "false");
            c = V034RunnerRegressionTest.withProperty("axiom.worker.heavy.xmx", "1g",
                    () -> AxiomRunner.run(manifest, List.of(
                            "fixture.ArchRulesTest#allocates", FAST + "#first", SLOW + "#first"), null, 2));
        } finally {
            System.setProperties(saved);
        }
        RunTimeline.Snapshot t = c.summary().timeline();
        assertEquals(3, c.summary().passed(), c.summary().failures().toString());
        assertTrue(t.normalDoneMs() >= 0L && t.normalDoneMs() <= t.heavyDoneMs(), "the other tests were done first: " + t);
    }

    @Test
    void theTimelineLineLeavesOutWhatDidNotHappen() {
        assertEquals("no failure | normal workers done at 1.5 s",
                RunTimeline.Snapshot.inProcess(-1L, 1500L).describe());
        assertEquals("first failure at 0.3 s | normal workers done at 41.2 s | heavy classes done at 312.3 s"
                        + " | worker JVMs: 14 normal + 1 heavy, 412.0 s alive, 388.1 s CPU",
                new RunTimeline.Snapshot(300L, 41_200L, 312_300L, 14, 1, 412_000L, 388_100L).describe());
        assertEquals("no failure | normal workers done at 2.0 s | worker JVMs: 3 normal, 5.0 s alive",
                new RunTimeline.Snapshot(-1L, 2_000L, -1L, 3, 0, 5_000L, -1L).describe());
    }

    @Test
    void aLauncherThatServesSeveralRunsGivesEachItsOwnNumbers() {
        WorkerLauncher.JvmStats stats = new WorkerLauncher.JvmStats();
        stats.started(WorkerLauncher.Kind.NORMAL);
        stats.ended(2_000_000_000L, 1_000_000_000L);
        WorkerLauncher.JvmStats.Snapshot before = stats.snapshot();
        stats.started(WorkerLauncher.Kind.NORMAL);
        stats.started(WorkerLauncher.Kind.HEAVY);
        stats.ended(3_000_000_000L, 500_000_000L);
        stats.ended(4_000_000_000L, -1L); // it had died: its CPU time is not known
        WorkerLauncher.JvmStats.Snapshot run = stats.snapshot().minus(before);
        assertEquals(new WorkerLauncher.JvmStats.Snapshot(1, 1, 7_000_000_000L, 500_000_000L, 1), run);

        WorkerLauncher.JvmStats.Snapshot noCpu = stats.snapshot().minus(stats.snapshot());
        assertEquals(-1L, noCpu.cpuNanos(), "no JVM whose CPU time could be read is not 0 s of CPU");
        assertEquals(-1L, new RunTimeline().snapshot(noCpu).jvmCpuMs());
    }

    @Test
    void anEarlyFailureLineIsOneReadableLine() {
        assertEquals("[axiom-runner] FAIL at 12.3 s: a.B#c -> [failed alone] expected 1",
                ForkedRun.earlyFailureLine(12.34, "a.B#c -> [failed alone] expected 1\n\tat a.B.c(B.java:3)"));
        String cut = ForkedRun.earlyFailureLine(0.0, "x".repeat(1000));
        assertTrue(cut.endsWith("xxx...") && cut.length() < 350, cut);
    }

    @Test
    void theMetricsFileHoldsTheNumbersOfTheRun(@TempDir Path temp) throws Exception {
        AxiomRunner.RunSummary s = new AxiomRunner.RunSummary(
                10, 9, 1, 120L, 5_000L, 5_120L, List.of("a.B#c -> boom"),
                List.of("heavy class a.Arch (:m, -Xmx4g): 3.0 s wall", "another note"),
                new RunTimeline.Snapshot(700L, 2_000L, 4_900L, 3, 1, 9_000L, 8_000L));
        AxiomRunner.CgroupMemory start = new AxiomRunner.CgroupMemory("v2", 8L << 30, 1L << 30, 0L, 0L, 0L);
        AxiomRunner.CgroupMemory end = new AxiomRunner.CgroupMemory("v2", 8L << 30, 6L << 30, 1L, 1L, 1L);
        List<String> lines = AxiomMain.runMetrics(s, AxiomRunner.Lane.ALL, 4, 7L << 30, 2L << 30, start, end);
        assertEquals(List.of(
                "axiom-run-metrics 1", "lane=all", "threads=4", "requested=10", "passed=9", "failed=1", "skipped=0",
                "setupMs=120", "execMs=5000", "totalMs=5120",
                "firstFailureMs=700", "normalDoneMs=2000", "heavyDoneMs=4900", "normalJvms=3", "heavyJvms=1",
                "jvmAliveMs=9000", "jvmCpuMs=8000",
                "memoryStartBytes=" + (7L << 30), "memoryLowestBytes=" + (2L << 30),
                "cgroup=v2", "cgroupLimitBytes=" + (8L << 30), "cgroupPeakBytes=" + (6L << 30),
                "cgroupPeakBeforeBytes=" + (1L << 30), "oomKills=1",
                "heavyClass=a.Arch (:m, -Xmx4g): 3.0 s wall"), lines);

        // Where nothing can be measured (macOS, a run inside this JVM), the keys are left out
        List<String> bare = AxiomMain.runMetrics(
                new AxiomRunner.RunSummary(1, 1, 0, 0L, 5L, 5L, List.of(), List.of(), RunTimeline.Snapshot.inProcess(-1L, 5L)),
                AxiomRunner.Lane.FAST, 1, -1L, -1L, null, null);
        assertTrue(bare.contains("lane=fast") && bare.contains("firstFailureMs=-1") && bare.contains("heavyDoneMs=-1"), bare.toString());
        assertFalse(bare.stream().anyMatch(l -> l.startsWith("memory") || l.startsWith("cgroup") || l.startsWith("jvmCpuMs")), bare.toString());
    }

    @Test
    void theCommandLineWritesTheMetricsAndReplacesThoseOfAnEarlierRun(@TempDir Path temp) throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        Path metrics = temp.resolve("out/run-metrics.txt");
        Files.createDirectories(metrics.getParent());
        Files.writeString(metrics, "axiom-run-metrics 1\nfailed=0\n");

        Properties saved = (Properties) System.getProperties().clone();
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        int exit;
        try {
            System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            exit = AxiomMain.runCli("run", "--manifest", manifest.toString(), "--tests", ALWAYS_FAILS + "#isBroken",
                    "--threads", "1", "--metrics-out", metrics.toString());
        } finally {
            System.setOut(out);
            System.setErr(err);
            System.setProperties(saved);
        }
        assertEquals(1, exit);
        List<String> lines = Files.readAllLines(metrics, StandardCharsets.UTF_8);
        assertEquals(AxiomMain.RUN_METRICS_HEADER, lines.get(0));
        assertTrue(lines.contains("failed=1") && lines.contains("lane=all") && lines.contains("normalJvms=1"), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.matches("firstFailureMs=\\d+")), lines.toString());
        assertTrue(capturedOut.toString(StandardCharsets.UTF_8).contains("[axiom-runner] Timeline: first failure at "),
                capturedOut.toString(StandardCharsets.UTF_8));
    }
}
