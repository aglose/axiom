package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.cli.BuildStatus;
import dev.axiom.runner.AxiomRunner;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression suite for the v0.3.3 field evaluation, CLI and selection side: the always-run
 * ArchUnit class as the critical path of every PR (lanes), a build that failed before the
 * changed module compiled (build status), memory held by build daemons, and the CI runner that
 * was lost without logs (cgroup OOM counters, memory budget).
 */
class V034CliRegressionTest {

    private static final String HEAVY = "dev.axiom.fixtures.ArchUnitMarkedFixture";
    private static final String FAST = "dev.axiom.fixtures.FastLaneFixture";
    private static final long GIB = 1024L * 1024L * 1024L;

    // ---- Lanes -----------------------------------------------------------------------------

    @Test
    void lanesSplitTheRunByTheArchUnitMarkerAndTogetherRunEverything(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        List<String> ids = List.of(HEAVY + "#layersAreRespected", HEAVY + "#noCycles", FAST + "#first", FAST + "#second");

        Output heavy = lane("heavy", true, () -> assertRun(manifest, ids, 2));
        assertTrue(heavy.err().contains("lane heavy: running 2 test(s) of 1 heavy class(es) (ArchUnit): " + HEAVY), heavy.err());
        assertTrue(heavy.err().contains("the fast lane holds the other 2 test(s)"), heavy.err());

        Output fast = lane("fast", true, () -> assertRun(manifest, ids, 2));
        assertTrue(fast.err().contains("lane fast: running 2 test(s); the heavy lane holds the other 2 test(s) in 1 heavy class(es): "
                + HEAVY), fast.err());

        Output all = lane("all", true, () -> assertRun(manifest, ids, 4));
        assertFalse(all.err().contains("[axiom-runner] lane"), "the default lane says nothing: " + all.err());

        // Forked workers honour the lane as well
        Output forked = lane("heavy", false, () -> assertRun(manifest, ids, 2));
        assertTrue(forked.err().contains("lane heavy: running 2 test(s)"), forked.err());
    }

    @Test
    void theRequestIsCheckedAsAWholeBeforeTheLaneAndAnEmptyLaneIsNotAnError(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);

        // Nothing of the request exists: fail closed, whichever lane is asked for
        lane("heavy", true, () -> assertThrows(IllegalStateException.class,
                () -> AxiomRunner.run(manifest, List.of("com.gone.NoSuchTest#t", "com.gone.Other#t"), null, 1)));
        lane("fast", true, () -> assertThrows(IllegalStateException.class,
                () -> AxiomRunner.run(manifest, List.of("com.gone.NoSuchTest#t"), null, 1)));

        // The request exists, it just has nothing in this lane
        Output emptyHeavy = lane("heavy", true, () -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(FAST + "#first", FAST + "#second"), null, 1);
            assertEquals(0, s.passed() + s.failed());
            assertEquals(2, s.totalRequested());
        });
        assertTrue(emptyHeavy.err().contains(
                "[axiom-runner] lane heavy: none of the 2 requested tests is in a heavy class; nothing to run"), emptyHeavy.err());
        Output emptyFast = lane("fast", true, () -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(HEAVY + "#noCycles"), null, 1);
            assertEquals(0, s.passed() + s.failed());
        });
        assertTrue(emptyFast.err().contains("lane fast: all of the 1 requested tests are in heavy classes"), emptyFast.err());

        // Through the CLI: an empty lane exits 0, a bad lane name is a usage error
        Output viaCli = cli(() -> assertEquals(0, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--lane", "heavy", "--in-process", "--threads", "1")));
        assertTrue(viaCli.err().contains("nothing to run"), viaCli.err());
        cli(() -> assertThrows(IllegalArgumentException.class, () -> AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--lane", "slow", "--in-process")));
        assertEquals(AxiomRunner.Lane.HEAVY, AxiomRunner.Lane.parse("Heavy"));
        assertEquals(AxiomRunner.Lane.ALL, AxiomRunner.Lane.parse(null));
    }

    @Test
    void selectReportsTheHeavyClassesAndWritesHeavyOut(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        Path repo = Files.createDirectories(temp.resolve("repo"));
        // Unsealed tests are always selected: the selection does not depend on the (empty) repository
        Path golden = golden(temp, HEAVY + "#layersAreRespected", HEAVY + "#noCycles", FAST + "#first");
        Path out = temp.resolve("out/selected.txt");
        Path heavyOut = temp.resolve("out/heavy.txt");

        Output o = cli(() -> assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", golden.toString(),
                "--out", out.toString(), "--manifest", manifest.toString(), "--heavy-out", heavyOut.toString())));
        assertTrue(o.out().contains("[axiom] 2 selected test(s) are in 1 heavy class(es) (ArchUnit): " + HEAVY
                + ". `axiomatic run --lane fast` runs the rest; run `--lane heavy` in a parallel job."), o.out());
        assertEquals(List.of(HEAVY + "#layersAreRespected", HEAVY + "#noCycles", FAST + "#first"),
                Files.readAllLines(out), "the selection itself is unchanged");
        assertEquals(List.of(HEAVY + "#layersAreRespected", HEAVY + "#noCycles"), Files.readAllLines(heavyOut));

        // No heavy test selected: the file is still written, empty
        Path onlyFast = golden(temp, FAST + "#first");
        Output none = cli(() -> assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", onlyFast.toString(),
                "--manifest", manifest.toString(), "--heavy-out", heavyOut.toString())));
        assertTrue(none.out().contains("No selected test is in a heavy class"), none.out());
        assertEquals("", Files.readString(heavyOut));

        // Without a manifest an empty --heavy-out would be a lie that skips the heavy job
        cli(() -> assertThrows(IllegalArgumentException.class, () -> AxiomMain.runCli("select", "--repo", repo.toString(),
                "--golden", golden.toString(), "--heavy-out", heavyOut.toString())));

        AxiomMain.HeavySelection hs = AxiomMain.heavySelection(
                List.of(FAST + "#first", HEAVY + "#noCycles", "not a test id"),
                AxiomRunner.indexTestClassRows(AxiomRunner.readManifest(manifest)));
        assertEquals(List.of(HEAVY + "#noCycles"), hs.tests());
        assertEquals(Set.of(HEAVY), hs.classes());
    }

    // ---- Build status ----------------------------------------------------------------------

    @Test
    void buildStatusParsesTheAgreedFormatAndIgnoresWhatItDoesNotKnow() {
        BuildStatus.Stamp s = BuildStatus.parse(List.of(
                "# written by axiom", "", "axiom-build-status 1", "outcome=failure",
                "failedTask=:training-programs:common:kspDebugKotlin", "futureKey=whatever", "no equals sign",
                "failedTask=:app:testDebugUnitTest", "finishedAtMs=1765000000000", "gradleVersion=8.14.2", "  "));
        assertEquals("failure", s.outcome());
        assertEquals(List.of(":training-programs:common:kspDebugKotlin", ":app:testDebugUnitTest"), s.failedTasks());
        assertEquals(1765000000000L, s.finishedAtMs());
        assertEquals("8.14.2", s.gradleVersion());

        assertThrows(IllegalArgumentException.class, () -> BuildStatus.parse(List.of("outcome=success")));
        assertThrows(IllegalArgumentException.class, () -> BuildStatus.parse(List.of("axiom-build-status 2", "outcome=success")));
        assertThrows(IllegalArgumentException.class, () -> BuildStatus.parse(List.of()));
    }

    @Test
    void buildStatusRefusesEverythingButASucceededBuild(@TempDir Path temp) {
        long now = 1_765_000_100_000L;

        BuildStatus.Decision missing = BuildStatus.decide(temp.resolve("nope.txt"), now);
        assertFalse(missing.proceed());
        assertTrue(missing.message().contains("does not exist or cannot be read"), missing.message());
        assertTrue(missing.message().contains("unsound"), missing.message());

        BuildStatus.Decision badHeader = decide(now, "outcome=success");
        assertFalse(badHeader.proceed());
        assertTrue(badHeader.message().contains("is not one Axiomatic can read"), badHeader.message());

        BuildStatus.Decision ok = decide(now, "axiom-build-status 1", "outcome=success",
                "finishedAtMs=1765000058000", "gradleVersion=8.14.2", "someNewKey=1");
        assertTrue(ok.proceed());
        assertEquals("[axiom] Build status: success (finished 42 s ago, Gradle 8.14.2)", ok.message());

        BuildStatus.Decision ksp = decide(now, "axiom-build-status 1", "outcome=failure",
                "failedTask=:training-programs:common:kspDebugKotlin", "failedTask=:app:testDebugUnitTest",
                "finishedAtMs=1765000000000");
        assertFalse(ksp.proceed());
        assertEquals(List.of(":training-programs:common:kspDebugKotlin", ":app:testDebugUnitTest"), ksp.blocking());
        assertTrue(ksp.message().startsWith("[axiom] ERROR: the build FAILED (finished 100 s ago) in 2 task(s): "
                + ":training-programs:common:kspDebugKotlin"), ksp.message());

        // A failed test task refuses too: without --continue, Gradle compiled nothing after it,
        // and the stamp cannot prove --continue (the configuration cache repeats a recorded value)
        BuildStatus.Decision tests = decide(now, "axiom-build-status 1", "outcome=failure",
                "failedTask=:app:testDebugUnitTest", "finishedAtMs=1765000000000");
        assertFalse(tests.proceed(), tests.message());
        assertTrue(tests.message().contains("compile-only Gradle invocation"), tests.message());
        // A failure that names no task (configuration) and an outcome nobody wrote are refused
        assertFalse(decide(now, "axiom-build-status 1", "outcome=failure").proceed());
        assertFalse(decide(now, "axiom-build-status 1", "finishedAtMs=1").proceed());
        assertFalse(decide(now, "axiom-build-status 1", "outcome=partial").proceed());
        // A success that lists a failed compile task is not believed
        assertFalse(decide(now, "axiom-build-status 1", "outcome=success",
                "failedTask=:app:compileDebugKotlin").proceed());
    }

    @Test
    void selectFailsOnATestNothingWouldRunAndDropsTestsOfDeletedClasses(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        Path repo = Files.createDirectories(temp.resolve("repo"));
        // A test class that exists at HEAD but is in no test task of the manifest
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, "com/example/OrphanTest", null,
                "java/lang/Object", null);
        cw.visitEnd();
        Path cls = repo.resolve("orphan/build/classes/java/test/com/example/OrphanTest.class");
        Files.createDirectories(cls.getParent());
        Files.write(cls, cw.toByteArray());
        Path out = temp.resolve("selected.txt");

        // Deleted at HEAD: left out with a note, not an error
        Path deleted = golden(temp, FAST + "#first", "com.gone.DeletedTest#t");
        Output d = cli(() -> assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", deleted.toString(),
                "--out", out.toString(), "--manifest", manifest.toString())));
        assertTrue(d.out().contains("are in classes deleted at HEAD and are left out"), d.out());
        assertEquals(List.of(FAST + "#first"), Files.readAllLines(out));

        // Still at HEAD but no task runs it: exit 4, so a PR cannot pass on tests that never ran
        Path orphan = golden(temp, FAST + "#first", "com.example.OrphanTest#t");
        Output o = cli(() -> assertEquals(AxiomMain.EXIT_UNRUNNABLE, AxiomMain.runCli("select", "--repo", repo.toString(),
                "--golden", orphan.toString(), "--out", out.toString(), "--manifest", manifest.toString())));
        assertTrue(o.err().contains("com.example.OrphanTest"), o.err());
        assertTrue(o.err().contains("in no test task of the manifest"), o.err());

        // Without a manifest there is nothing to check against
        cli(() -> assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", orphan.toString(),
                "--out", out.toString())));
    }

    @Test
    void runFailsWhenARequestedTestIsOnNoClasspathUnlessAllowed(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        Output failed = cli(() -> assertEquals(1, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first,com.gone.NoSuchTest#t", "--in-process", "--threads", "1")));
        assertTrue(failed.out().contains("1 tests executed (1 passed, 0 failed)"), failed.out());
        assertTrue(failed.err().contains("1 requested test(s) are on no module classpath"), failed.err());

        cli(() -> assertEquals(0, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first,com.gone.NoSuchTest#t", "--in-process", "--threads", "1", "--allow-unmatched")));
        cli(() -> assertEquals(0, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--in-process", "--threads", "1")));
    }

    @Test
    void theTaskExcludePatternsMatchAsGradleMatchesThem() {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of(), List.of(), 0L, null,
                List.of("ui/*.class", "**/screenshot/**", "**/generated", "legacy/", "/abs//Dup?.class"), Map.of());
        assertFalse(launch.patternsAllow("ui/PreviewTest.class"));
        assertFalse(launch.patternsAllow("ui/PreviewTest$Inner.class"), "* matches '$' too");
        assertTrue(launch.patternsAllow("ui/nested/PreviewTest.class"), "* stays within one directory");
        assertTrue(launch.patternsAllow("app/ui/PreviewTest.class"), "the pattern starts at the classes directory");
        assertFalse(launch.patternsAllow("screenshot/ColorsTest.class"));
        assertFalse(launch.patternsAllow("com/example/screenshot/deep/ColorsTest.class"));
        assertFalse(launch.patternsAllow("com/example/generated/Thing.class"), "an excluded directory excludes its contents");
        assertFalse(launch.patternsAllow("legacy/OldTest.class"), "a pattern ending with / ends with **");
        assertFalse(launch.patternsAllow("abs/Dup1.class"), "empty names in a pattern are dropped, as Gradle drops them");
        assertTrue(launch.patternsAllow("abs/Dup12.class"));
        assertTrue(launch.patternsAllow("com/example/RateTest.class"));
        assertTrue(launch.patternsAllow("com/example/screenshotter/RateTest.class"));

        // A class this task leaves out is one Gradle does not run only if every other test task of the project leaves it out
        AxiomRunner.Launch alone = new AxiomRunner.Launch(null, null, List.of(), List.of(), 0L, null,
                List.of("ui/*.class"), Map.of());
        assertTrue(alone.noTaskOfTheProjectRuns("ui/PreviewTest.class"));
        assertFalse(alone.noTaskOfTheProjectRuns("com/example/RateTest.class"));
        AxiomRunner.Launch withOthers = new AxiomRunner.Launch(null, null, List.of(), List.of(), 0L, null,
                List.of("ui/*.class"), Map.of("testReleaseUnitTest", List.of("ui/**"), "screenshotTest", List.of()));
        assertFalse(withOthers.noTaskOfTheProjectRuns("ui/PreviewTest.class"), "screenshotTest may run it");
        AxiomRunner.Launch othersExcludeToo = new AxiomRunner.Launch(null, null, List.of(), List.of(), 0L, null,
                List.of("ui/*.class"), Map.of("testReleaseUnitTest", List.of("ui/**")));
        assertTrue(othersExcludeToo.noTaskOfTheProjectRuns("ui/PreviewTest.class"));

        // The manifest column carries them; an old column has none
        AxiomRunner.Launch decoded = AxiomRunner.Launch.decode(withOthers.encode());
        assertEquals(withOthers.excludes(), decoded.excludes());
        assertEquals(new java.util.TreeMap<>(withOthers.otherTaskExcludes()), decoded.otherTaskExcludes());
        AxiomRunner.Launch old = AxiomRunner.Launch.decode(new AxiomRunner.Launch(null, null, List.of(), List.of(), 0L, null).encode());
        assertEquals(List.of(), old.excludes());
        assertEquals(Map.of(), old.otherTaskExcludes());
    }

    @Test
    void aNestedClassIsJudgedByItsOwnClassFileAndAClassAnotherTaskMayRunStaysUnknown(@TempDir Path temp) throws Exception {
        Path dir = Files.createDirectories(temp.resolve("classes/p"));
        for (String name : List.of("FooScreenshotTest", "FooScreenshotTest$Logic", "BarTest", "ui/PreviewTest")) {
            Path f = dir.resolve(name + ".class");
            Files.createDirectories(f.getParent());
            Files.write(f, new byte[] {(byte) 0xCA, (byte) 0xFE});
        }
        Map<String, AxiomRunner.ModuleClasspath> rows = new java.util.LinkedHashMap<>();
        Path manifest = temp.resolve("classpaths.tsv");
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of(), List.of(temp.resolve("classes")), 0L, null,
                List.of("**/*ScreenshotTest.class", "p/ui/**"), Map.of("integrationTest", List.of("**/*ScreenshotTest.class")));
        Files.writeString(manifest, ":m\ttest\t" + temp + "\t" + temp.resolve("classes") + "\t\t\t" + launch.encode() + "\n");
        rows.putAll(AxiomRunner.readManifest(manifest));
        java.util.Set<String> filteredOut = new java.util.TreeSet<>();
        Map<String, List<AxiomRunner.ClassLocation>> index = AxiomRunner.indexTestClassRows(rows, filteredOut);

        // Gradle runs FooScreenshotTest$Logic: its own file does not match the pattern
        assertFalse(AxiomRunner.locateAll(index, "p.FooScreenshotTest$Logic").isEmpty());
        assertTrue(AxiomRunner.locateAll(index, "p.FooScreenshotTest").isEmpty());
        assertEquals(java.util.Set.of("p.FooScreenshotTest"), filteredOut, "integrationTest may run p.ui.PreviewTest");
        assertFalse(AxiomRunner.locateAll(index, "p.BarTest").isEmpty());
    }

    @Test
    void aTestThatItsTaskPatternsLeaveOutIsNotRunAndDoesNotFailTheJob(@TempDir Path temp) throws Exception {
        // As under Gradle: the class is in the task's test classes directory, and an exclude pattern leaves it out
        Path classesDir = Path.of(dev.axiom.fixtures.FastLaneFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of(), List.of(classesDir), 0L, null,
                List.of("dev/axiom/fixtures/FastLane*.class"), Map.of());
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":fixture\ttest\t" + temp + "\t" + V033RegressionTest.fixtureClasspath() + "\t\t\t"
                + launch.encode() + "\n", StandardCharsets.UTF_8);

        Output run = cli(() -> assertEquals(0, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--in-process", "--threads", "1")));
        assertTrue(run.err().contains("1 of 1 requested tests are in classes that the exclude patterns of every test task"
                + " of their project leave out"), run.err());
        assertFalse(run.err().contains("no module classpath"), run.err());

        // A test that is on no classpath at all still fails the run
        Output gone = cli(() -> assertEquals(1, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first," + HEAVY + "#noCycles,com.gone.NoSuchTest#t", "--in-process", "--threads", "1")));
        assertTrue(gone.err().contains("1 requested test(s) are on no module classpath"), gone.err());

        // select leaves it out with a note instead of failing with exit 4
        Path repo = Files.createDirectories(temp.resolve("repo"));
        for (String name : List.of("FastLaneFixture", "ArchUnitMarkedFixture")) {
            Path cls = repo.resolve("fixture/build/classes/java/test/dev/axiom/fixtures/" + name + ".class");
            Files.createDirectories(cls.getParent());
            Files.copy(classesDir.resolve("dev/axiom/fixtures/" + name + ".class"), cls);
        }
        Path out = temp.resolve("selected.txt");
        Path golden = golden(temp, FAST + "#first", HEAVY + "#noCycles");
        Output select = cli(() -> assertEquals(0, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden",
                golden.toString(), "--out", out.toString(), "--manifest", manifest.toString())));
        assertTrue(select.out().contains("2 selected test(s) are in classes that the exclude patterns of every test task of"
                + " their project leave out"), select.out());
        List<String> selected = Files.readAllLines(out);
        assertTrue(selected.contains(HEAVY + "#noCycles"), selected.toString());
        assertTrue(selected.stream().noneMatch(t -> t.startsWith(FAST)), selected.toString());

        // Another test task of the project that does not exclude the class may run it: still exit 4 and 1
        AxiomRunner.Launch other = new AxiomRunner.Launch(null, null, List.of(), List.of(classesDir), 0L, null,
                List.of("dev/axiom/fixtures/FastLane*.class"), Map.of("integrationTest", List.of()));
        Files.writeString(manifest, ":fixture\ttest\t" + temp + "\t" + V033RegressionTest.fixtureClasspath() + "\t\t\t"
                + other.encode() + "\n", StandardCharsets.UTF_8);
        cli(() -> assertEquals(AxiomMain.EXIT_UNRUNNABLE, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden",
                golden.toString(), "--out", out.toString(), "--manifest", manifest.toString())));
        Output unknown = cli(() -> assertEquals(1, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first," + HEAVY + "#noCycles", "--in-process", "--threads", "1")));
        assertTrue(unknown.err().contains("1 requested test(s) are on no module classpath"), unknown.err());
    }

    @Test
    void daemonRunFailsWhenARequestedTestIsOnNoClasspath(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        int port;
        try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
            port = free.getLocalPort();
        }
        int daemonPort = port;
        cli(() -> dev.axiom.runner.AxiomDaemon.startServer(daemonPort, manifest, null, 1));
        try {
            // Before: HTTP 200 and exit 0, with the missing test only in a warning on the daemon's stderr
            Output missing = cli(() -> assertEquals(1, dev.axiom.runner.AxiomDaemon.sendRunRequest(
                    daemonPort, FAST + "#first,com.gone.NoSuchTest#t", false)));
            assertTrue(missing.out().contains("1 tests (1 passed, 0 failed)"), missing.out());
            assertTrue(missing.out().contains("1 requested test(s) are on no module classpath"), missing.out());
            assertTrue(missing.out().contains("(HTTP 500)"), missing.out());

            Output ok = cli(() -> assertEquals(0, dev.axiom.runner.AxiomDaemon.sendRunRequest(
                    daemonPort, FAST + "#first", false)));
            assertFalse(ok.out().contains("no module classpath"), ok.out());
        } finally {
            java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + daemonPort + "/shutdown")).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
        }
    }

    @Test
    void aRefusedBuildExitsWithCode3BeforeAnythingRuns(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        Path repo = Files.createDirectories(temp.resolve("repo"));
        Path golden = golden(temp, FAST + "#first");
        Path out = temp.resolve("selected.txt");
        Path failed = Files.writeString(temp.resolve("status-failed.txt"),
                "axiom-build-status 1\noutcome=failure\nfailedTask=:feature:kspDebugKotlin\nfinishedAtMs=" + System.currentTimeMillis() + "\n");

        Output select = cli(() -> assertEquals(3, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", golden.toString(),
                "--out", out.toString(), "--build-status", failed.toString())));
        assertTrue(select.err().contains("[axiom] ERROR: the build FAILED (finished "), select.err());
        assertTrue(select.err().contains(":feature:kspDebugKotlin"), select.err());
        assertFalse(Files.exists(out), "a refused selection writes no selection");

        Output missing = cli(() -> assertEquals(3, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden", golden.toString(),
                "--build-status", temp.resolve("never-written.txt").toString())));
        assertTrue(missing.err().contains("does not exist"), missing.err());

        Output run = cli(() -> assertEquals(3, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--in-process", "--threads", "1", "--build-status", failed.toString())));
        assertFalse(run.out().contains("tests executed"), "nothing ran: " + run.out());

        // A failed test task is refused by select and run alike
        Path testFailed = Files.writeString(temp.resolve("status-tests.txt"),
                "axiom-build-status 1\noutcome=failure\nfailedTask=:fixture:test\nfinishedAtMs=" + System.currentTimeMillis() + "\n");
        cli(() -> assertEquals(3, AxiomMain.runCli("select", "--repo", repo.toString(), "--golden",
                golden.toString(), "--manifest", manifest.toString(), "--build-status", testFailed.toString())));
        cli(() -> assertEquals(3, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--in-process", "--threads", "1", "--build-status", testFailed.toString())));
        // A succeeded build lets both go on
        Path ok = Files.writeString(temp.resolve("status-ok.txt"),
                "axiom-build-status 1\noutcome=success\nfinishedAtMs=" + System.currentTimeMillis() + "\n");
        Output ran = cli(() -> assertEquals(0, AxiomMain.runCli("run", "--manifest", manifest.toString(),
                "--tests", FAST + "#first", "--in-process", "--threads", "1", "--build-status", ok.toString())));
        assertTrue(ran.out().contains("1 tests executed (1 passed, 0 failed)"), ran.out());
    }

    // ---- Build daemons ---------------------------------------------------------------------

    @Test
    void daemonsThisRunIsPartOfAreNeverStopped() {
        // init(1) <- shell(10) <- Gradle daemon(50) <- axiom(100), run from an Exec task
        Map<Long, Long> parents = new HashMap<>();
        parents.put(100L, 50L);
        parents.put(50L, 10L);
        parents.put(10L, 1L);
        parents.put(60L, 50L); // a worker of the build that runs axiom
        parents.put(70L, 1L); // a Kotlin daemon of an earlier build
        parents.put(80L, 1L); // another Gradle daemon
        parents.put(90L, 80L); // its worker
        AxiomRunner.BuildDaemon ancestor = daemon(50L, "Gradle daemon");
        AxiomRunner.BuildDaemon siblingWorker = daemon(60L, "Gradle worker");
        AxiomRunner.BuildDaemon kotlin = daemon(70L, "Kotlin daemon");
        AxiomRunner.BuildDaemon other = daemon(80L, "Gradle daemon");
        AxiomRunner.BuildDaemon otherWorker = daemon(90L, "Gradle worker");
        AxiomRunner.BuildDaemon self = daemon(100L, "Gradle worker");

        AxiomRunner.DaemonStopPlan plan = AxiomRunner.planDaemonStop(
                List.of(ancestor, siblingWorker, kotlin, other, otherWorker, self), 100L, parents::get);
        assertEquals(List.of(other, otherWorker), plan.stop());
        // Inside a Gradle build every Kotlin daemon is spared: the build may be compiling with it
        assertEquals(List.of(ancestor, siblingWorker, kotlin, self), plan.spared());

        // A parent chain that loops (pid reuse) still ends
        Map<Long, Long> loop = Map.of(100L, 10L, 10L, 100L);
        assertEquals(List.of(kotlin), AxiomRunner.planDaemonStop(List.of(kotlin), 100L, loop::get).stop());

        // The real chain of this test JVM: its parent (the Gradle daemon running this build) is spared
        long me = ProcessHandle.current().pid();
        long parent = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(-1L);
        AxiomRunner.DaemonStopPlan real = AxiomRunner.planDaemonStop(
                List.of(daemon(parent, "Gradle daemon")), me,
                pid -> ProcessHandle.of(pid).flatMap(ProcessHandle::parent).map(ProcessHandle::pid).orElse(null));
        assertTrue(real.stop().isEmpty(), "never an ancestor of this process: " + real);
    }

    @Test
    void onlyThisJobsDaemonsAreStoppedAndNeverThoseOfANoDaemonBuildRunningAxiom() {
        // shell(10) <- `gradlew --no-daemon` client JVM(20) <- axiom(100); its worker 30 compiles
        Map<Long, Long> parents = new HashMap<>();
        parents.put(100L, 20L);
        parents.put(20L, 10L);
        parents.put(30L, 20L);
        parents.put(40L, 1L);
        parents.put(50L, 1L);
        AxiomRunner.BuildDaemon clientsWorker = daemon(30L, "Gradle worker");
        AxiomRunner.BuildDaemon kotlin = daemon(40L, "Kotlin daemon");
        AxiomRunner.BuildDaemon stale = daemon(50L, "Gradle daemon");
        AxiomRunner.DaemonStopPlan inBuild = AxiomRunner.planDaemonStop(
                List.of(clientsWorker, kotlin, stale), 100L, parents::get, pid -> pid == 20L, pid -> true);
        assertEquals(List.of(stale), inBuild.stop());
        assertEquals(List.of(clientsWorker, kotlin), inBuild.spared());

        // Run from a plain shell: another job's daemons (another user or cgroup) are left alone
        Map<Long, Long> shell = Map.of(100L, 10L, 40L, 1L, 50L, 1L);
        AxiomRunner.DaemonStopPlan plain = AxiomRunner.planDaemonStop(
                List.of(kotlin, stale), 100L, shell::get, pid -> false, pid -> pid == 40L);
        assertEquals(List.of(kotlin), plain.stop());
        assertEquals(List.of(stale), plain.otherJobs());
        assertTrue(plain.spared().isEmpty());

        String job = "0::/system.slice/runner-a.service";
        assertTrue(AxiomRunner.sameJob("ci", "ci", job, job));
        assertFalse(AxiomRunner.sameJob("ci", "ci", job, "0::/system.slice/runner-b.service"), "another runner's cgroup");
        assertFalse(AxiomRunner.sameJob("ci", "ci", job, null), "a cgroup that cannot be read is not this job's");
        assertFalse(AxiomRunner.sameJob("ci", "other", job, job), "another user");
        assertFalse(AxiomRunner.sameJob(null, "ci", null, null), "unknown user");
        assertTrue(AxiomRunner.sameJob("dev", "dev", null, null), "no cgroups (macOS): the user decides");
    }

    @Test
    void aStoppedDaemonThatNobodyReapsCountsAsStopped(@TempDir Path temp) throws Exception {
        Path proc = temp.resolve("proc");
        write(Files.createDirectories(proc.resolve("41")), "stat", "41 (java) Z 1 41 41 0 -1 4194308 0 0");
        write(Files.createDirectories(proc.resolve("42")), "stat", "42 (my (odd) name) S 1 42 42 0 -1");
        write(Files.createDirectories(proc.resolve("43")), "stat", "43 (java) X 1");
        assertTrue(AxiomRunner.isZombie(proc, 41L));
        assertFalse(AxiomRunner.isZombie(proc, 42L), "the state follows the last ')'");
        assertTrue(AxiomRunner.isZombie(proc, 43L));
        assertFalse(AxiomRunner.isZombie(proc, 44L), "no such process: not a zombie (isAlive decides)");
    }

    @Test
    void aZombieWhoseOtherThreadsAreStillExitingHasNotGivenItsMemoryBack(@TempDir Path temp) throws Exception {
        // The 20th field is num_threads. The main thread of an exiting JVM is Z while the
        // other threads, and with them the heap, are still there.
        Path proc = temp.resolve("proc");
        String upToThreads = " (java) Z 1 7 1 0 -1 4228428 5519 0 0 0 310 119 0 0 20 0 ";
        String rest = " 0 30177 0 0 18446744073709551615 0 0 0 0 0 0 0 0 0 0 0 0 17 3 0 0 0 0 0";
        write(Files.createDirectories(proc.resolve("45")), "stat", "45" + upToThreads + "6" + rest);
        write(Files.createDirectories(proc.resolve("46")), "stat", "46" + upToThreads + "1" + rest);
        write(Files.createDirectories(proc.resolve("47")), "stat", "47 (a b) c)" + upToThreads.substring(7) + "2" + rest);
        assertFalse(AxiomRunner.isZombie(proc, 45L), "5 more threads are exiting: the memory is still held");
        assertTrue(AxiomRunner.isZombie(proc, 46L), "only the main thread's entry is left");
        assertFalse(AxiomRunner.isZombie(proc, 47L), "fields are counted from the last ')'");
    }

    @Test
    void badSizingFlagsFailBeforeAnyDaemonIsStopped() {
        Map<String, String> flags = new HashMap<>();
        flags.put("max-workers", "twelve");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateSizingFlags(flags));
        assertTrue(e.getMessage().contains("--max-workers"), e.getMessage());
        flags.clear();
        flags.put("heavy-heap", "lots");
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateSizingFlags(flags));
        flags.clear();
        flags.put("threads", "x");
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateSizingFlags(flags));
        flags.clear();
        flags.put("threads", "4");
        flags.put("worker-heap", "1g");
        flags.put("memory-reserve", "512m");
        AxiomMain.validateSizingFlags(flags);
    }

    @Test
    void missingRunInputsAndOddFlagsAreCaughtBeforeAnyDaemonIsStopped(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        Map<String, String> flags = new HashMap<>();
        flags.put("manifest", manifest.toString());
        flags.put("golden", temp.resolve("restore-missed.axg").toString());
        IllegalArgumentException all = assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateRunInputs(flags));
        assertTrue(all.getMessage().contains("--tests ALL"), all.getMessage());
        flags.put("tests", "@" + temp.resolve("selected.txt"));
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateRunInputs(flags));
        Files.writeString(temp.resolve("selected.txt"), "");
        AxiomMain.validateRunInputs(flags);
        flags.put("manifest", temp.resolve("nope.tsv").toString());
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateRunInputs(flags));

        // The pre-check and the real parse agree on --threads, and a zero heap is refused
        Map<String, String> sizing = new HashMap<>();
        sizing.put("threads", " 4 ");
        AxiomMain.validateSizingFlags(sizing);
        sizing.put("threads", "0");
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateSizingFlags(sizing));
        sizing.clear();
        sizing.put("worker-heap", "0");
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.validateSizingFlags(sizing));
        sizing.clear();
        sizing.put("memory-reserve", "0");
        AxiomMain.validateSizingFlags(sizing);
    }

    @Test
    void theHeavyClassCostGoesNextToTheSummaryAndOtherNotesToStderr() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AxiomMain.printNotes(List.of("heavy class com.x.ArchTest (:app, -Xmx4g): 30.0 s wall", "something else"),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals("[axiom-runner] heavy class com.x.ArchTest (:app, -Xmx4g): 30.0 s wall" + System.lineSeparator(),
                out.toString(StandardCharsets.UTF_8));
        assertEquals("  NOTE: something else" + System.lineSeparator(), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void cgroupV1KillCountersAreLocalSoTheSystemWideCountStillWarns() {
        AxiomRunner.CgroupMemory start = new AxiomRunner.CgroupMemory("v1", 48 * GIB, 10 * GIB, 0L, 0L, 5L);
        AxiomRunner.CgroupMemory end = new AxiomRunner.CgroupMemory("v1", 48 * GIB, 20 * GIB, 0L, 0L, 6L);
        assertTrue(AxiomRunner.describeCgroupMemory(start, end).startsWith("WARNING"));
    }

    @Test
    void runningAllWithoutAGoldenStoreFailsInsteadOfPassingEmpty(@TempDir Path temp) throws Exception {
        Path manifest = fixtureManifest(temp);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> AxiomRunner.run(
                manifest, List.of("ALL"), temp.resolve("restore-missed.axg"), 1));
        assertTrue(e.getMessage().contains("--tests ALL"), e.getMessage());
    }

    @Test
    void systemWideOomKillsDoNotBlameThisRunWhenItsCgroupCountedNone() {
        AxiomRunner.CgroupMemory start = new AxiomRunner.CgroupMemory("v2", 48 * GIB, 10 * GIB, 0L, 0L, 5L);
        AxiomRunner.CgroupMemory end = new AxiomRunner.CgroupMemory("v2", 48 * GIB, 20 * GIB, 0L, 0L, 6L);
        String line = AxiomRunner.describeCgroupMemory(start, end);
        assertTrue(line.startsWith("Memory cgroup v2: 0 OOM kill(s) during the run, 1 system-wide (other cgroups count there too)"), line);
        // Only the host counter exists: that is all there is to go by
        AxiomRunner.CgroupMemory hostOnly0 = new AxiomRunner.CgroupMemory("none", -1L, -1L, -1L, -1L, 5L);
        AxiomRunner.CgroupMemory hostOnly1 = new AxiomRunner.CgroupMemory("none", -1L, -1L, -1L, -1L, 6L);
        assertTrue(AxiomRunner.describeCgroupMemory(hostOnly0, hostOnly1).startsWith("WARNING"));
    }

    @Test
    void stoppingAProcessAsksFirstAndKillsWhatDoesNotListen() throws Exception {
        Process polite = new ProcessBuilder("sleep", "60").start();
        Process stubborn = new ProcessBuilder("sh", "-c", "trap '' TERM; echo ready; while true; do sleep 0.1; done").start();
        try {
            assertEquals('r', stubborn.getInputStream().read(), "the trap must be set before SIGTERM arrives");
            AxiomRunner.BuildDaemon p = daemon(polite.pid(), "Gradle daemon");
            AxiomRunner.BuildDaemon s = daemon(stubborn.pid(), "Kotlin daemon");
            AxiomRunner.BuildDaemon gone = daemon(Long.MAX_VALUE - 1L, "Gradle worker");
            AxiomRunner.DaemonStopResult r = AxiomRunner.stopProcesses(List.of(p, s, gone), 3_000L);
            assertTrue(r.stopped().containsAll(List.of(p, s, gone)), r.toString());
            assertEquals(List.of(s), r.killed(), "only the one that ignored SIGTERM was killed");
            assertTrue(r.alive().isEmpty(), r.toString());
            assertTrue(polite.waitFor(5, TimeUnit.SECONDS));
            assertTrue(stubborn.waitFor(5, TimeUnit.SECONDS));
        } finally {
            polite.destroyForcibly();
            stubborn.destroyForcibly();
        }
    }

    // ---- Memory diagnostics ----------------------------------------------------------------

    @Test
    void cgroupV2CountersAreReadFromTheNearestCgroupWithALimit(@TempDir Path temp) throws Exception {
        Path proc = Files.createDirectories(temp.resolve("proc/self"));
        Files.writeString(proc.resolve("cgroup"), "0::/ci.slice/job.scope\n");
        Files.writeString(temp.resolve("proc/vmstat"), "pgfault 1\noom_kill 5\n");
        Path cg = temp.resolve("cgroup");
        Path job = Files.createDirectories(cg.resolve("ci.slice/job.scope"));
        write(job, "memory.max", "max");
        write(job, "memory.events", "low 0\nhigh 0\nmax 0\noom 0\noom_kill 0\n");
        Path slice = cg.resolve("ci.slice");
        write(slice, "memory.max", Long.toString(48 * GIB));
        write(slice, "memory.events", "low 0\nhigh 0\nmax 40\noom 3\noom_kill 2\noom_group_kill 0\n");
        write(slice, "memory.peak", Long.toString(30 * GIB));

        AxiomRunner.CgroupMemory start = AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg);
        assertEquals(new AxiomRunner.CgroupMemory("v2", 48 * GIB, 30 * GIB, 3L, 2L, 5L), start);

        write(slice, "memory.peak", Long.toString(47 * GIB));
        AxiomRunner.CgroupMemory calm = AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg);
        assertEquals("Memory cgroup v2: 0 OOM kill(s) during the run, peak 47.0 GiB (30.0 GiB before the run), limit 48.0 GiB",
                AxiomRunner.describeCgroupMemory(start, calm));

        write(slice, "memory.events", "low 0\nhigh 0\nmax 41\noom 4\noom_kill 3\n");
        String killed = AxiomRunner.describeCgroupMemory(start, AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg));
        assertTrue(killed.startsWith("WARNING: processes were killed for lack of memory during this run (cgroup v2: "
                + "1 OOM kill(s) during the run (limit reached 1 time(s))"), killed);

        // Without a limit anywhere the nearest cgroup with the counters is used; no memory.peak on older kernels
        Files.delete(slice.resolve("memory.max"));
        Files.delete(slice.resolve("memory.peak"));
        AxiomRunner.CgroupMemory unlimited = AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg);
        assertEquals(new AxiomRunner.CgroupMemory("v2", -1L, -1L, 0L, 0L, 5L), unlimited);
        assertEquals("Memory cgroup v2: 0 OOM kill(s) during the run, peak unknown, no limit",
                AxiomRunner.describeCgroupMemory(unlimited, unlimited));
    }

    @Test
    void cgroupV1AndHybridLayoutsAreRead(@TempDir Path temp) throws Exception {
        Path proc = Files.createDirectories(temp.resolve("proc/self"));
        // Hybrid: the unified hierarchy has no memory controller, the v1 one has
        Files.writeString(proc.resolve("cgroup"), "12:cpu,cpuacct:/docker/abc\n4:memory:/docker/abc\n0::/docker/abc\n");
        Path cg = temp.resolve("cgroup");
        Files.createDirectories(cg.resolve("docker/abc"));
        Path mem = Files.createDirectories(cg.resolve("memory/docker/abc"));
        write(mem, "memory.limit_in_bytes", Long.toString(8 * GIB));
        write(mem, "memory.max_usage_in_bytes", Long.toString(7 * GIB));
        write(mem, "memory.oom_control", "oom_kill_disable 0\nunder_oom 0\noom_kill 1\n");
        write(cg.resolve("memory"), "memory.limit_in_bytes", "9223372036854771712");
        write(cg.resolve("memory"), "memory.oom_control", "oom_kill_disable 0\nunder_oom 0\noom_kill 9\n");

        AxiomRunner.CgroupMemory v1 = AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg);
        assertEquals(new AxiomRunner.CgroupMemory("v1", 8 * GIB, 7 * GIB, -1L, 1L, -1L), v1);
        write(mem, "memory.oom_control", "oom_kill_disable 0\nunder_oom 1\noom_kill 2\n");
        String line = AxiomRunner.describeCgroupMemory(v1, AxiomRunner.readCgroupMemory(temp.resolve("proc"), cg));
        assertTrue(line.startsWith("WARNING: processes were killed for lack of memory during this run (cgroup v1: 1 OOM kill(s)"), line);
        assertTrue(line.contains("limit 8.0 GiB"), line);

        // Nothing readable (macOS): nothing to say
        assertNull(AxiomRunner.readCgroupMemory(temp.resolve("nowhere"), temp.resolve("nowhere")));
        assertNull(AxiomRunner.describeCgroupMemory(null, null));
        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux")) {
            assertNull(AxiomRunner.cgroupMemory());
        }
    }

    @Test
    void theMemoryBudgetCapsWhatTheSizingPlansWith() {
        assertEquals(24 * GIB, AxiomMain.memoryBudget("24g", null));
        assertEquals(24 * GIB, AxiomMain.memoryBudget("24g", "8g"), "the flag wins over the environment");
        assertEquals(8 * GIB, AxiomMain.memoryBudget(null, "8g"));
        assertEquals(-1L, AxiomMain.memoryBudget(null, null));
        assertEquals(-1L, AxiomMain.memoryBudget(null, " "));
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.memoryBudget("lots", null));
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.memoryBudget("0", null));
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.memoryBudget("true", null), "--memory-budget without a value");
        assertThrows(IllegalArgumentException.class, () -> AxiomMain.memoryBudget(null, "-3g"));

        assertEquals(24 * GIB, AxiomMain.budgetedAvailable(40 * GIB, 24 * GIB));
        assertEquals(16 * GIB, AxiomMain.budgetedAvailable(16 * GIB, 24 * GIB), "a budget never adds memory");
        assertEquals(24 * GIB, AxiomMain.budgetedAvailable(-1L, 24 * GIB));
        assertEquals(40 * GIB, AxiomMain.budgetedAvailable(40 * GIB, -1L));

        AxiomRunner.WorkerSizing capped = AxiomRunner.sizeWorkers(15, AxiomMain.budgetedAvailable(48 * GIB, 24 * GIB), null, null);
        assertTrue(capped.budgetBytes() <= 24 * GIB, capped.toString());
        assertTrue(capped.workers() < AxiomRunner.sizeWorkers(15, 48 * GIB, null, null).workers()
                || !capped.heap().equals(AxiomRunner.sizeWorkers(15, 48 * GIB, null, null).heap()), capped.toString());

        // A bad budget is refused before anything happens
        cli(() -> assertThrows(IllegalArgumentException.class, () -> AxiomMain.runCli("run", "--manifest", "/nowhere.tsv",
                "--memory-budget", "many")));
    }

    // ---- helpers ---------------------------------------------------------------------------

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private record Output(String out, String err) {}

    private static AxiomRunner.BuildDaemon daemon(long pid, String kind) {
        return new AxiomRunner.BuildDaemon(pid, kind, -1L, -1L);
    }

    private static BuildStatus.Decision decide(long now, String... lines) {
        return BuildStatus.decide(List.of(lines), "status.txt", now);
    }

    private static void write(Path dir, String name, String content) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), content);
    }

    private static void assertRun(Path manifest, List<String> ids, int expectedPassed) throws Exception {
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 2);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(expectedPassed, s.passed());
    }

    /** Runs {@code body} in a lane, in-process or forked, and returns what it printed. */
    private static Output lane(String lane, boolean inProcess, ThrowingRunnable body) {
        return cli(() -> {
            System.setProperty(AxiomRunner.LANE_PROPERTY, lane);
            System.setProperty(inProcess ? "axiom.runner.inprocess" : "axiom.runner.forked", "true");
            body.run();
        });
    }

    /**
     * Runs {@code body} with stdout and stderr captured, and puts the system properties back
     * afterwards: {@code axiom run} sets them for the rest of its process, and this JVM runs
     * other tests next.
     */
    private static Output cli(ThrowingRunnable body) {
        Properties saved = (Properties) System.getProperties().clone();
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        try {
            body.run();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            System.setOut(out);
            System.setErr(err);
            System.setProperties(saved);
        }
        String o = capturedOut.toString(StandardCharsets.UTF_8);
        String e = capturedErr.toString(StandardCharsets.UTF_8);
        System.out.print(o);
        System.err.print(e);
        return new Output(o, e);
    }

    /** One test task, {@code :fixture:test}, whose class path is this JVM's test class path. */
    private static Path fixtureManifest(Path temp) throws Exception {
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":fixture\ttest\t" + temp + "\t" + V033RegressionTest.fixtureClasspath() + "\t\t\n",
                StandardCharsets.UTF_8);
        return manifest;
    }

    /** A golden store whose tests are all unsealed, so every one of them is selected. */
    private static Path golden(Path temp, String... testIds) throws Exception {
        StringBuilder sb = new StringBuilder("#AXIOM-GOLDEN-V4 0 " + testIds.length + "\n");
        for (String id : testIds) sb.append("T\t").append(id).append("\t1\t0\t1000\t\n");
        Path golden = Files.createTempFile(temp, "golden", ".axg");
        Files.writeString(golden, sb.toString(), StandardCharsets.UTF_8);
        return golden;
    }
}
