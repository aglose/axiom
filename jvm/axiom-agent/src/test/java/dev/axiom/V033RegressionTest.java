package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import dev.axiom.runner.AxiomRunner;
import dev.axiom.runner.TestExecution;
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

/**
 * Regression suite for what the v0.3.2 field trial still found: tests that need their module's
 * working directory (ArchUnit freeze stores), requested names that are no longer in their
 * class, modules with several test tasks, and classes that only fail in the company of others.
 */
class V033RegressionTest {

    private static final String LIKE_GRADLE = "dev.axiom.fixtures.GradleLikeWorkerFixture";
    private static final String POLLUTER = "dev.axiom.fixtures.PollutingFixture";
    private static final String VICTIM = "dev.axiom.fixtures.VictimOfPollutionFixture";
    private static final String PARAMS = "dev.axiom.fixtures.JUnitParamsFixture";

    // ---- Workers are launched the way Gradle launches a test JVM ---------------------------

    @Test
    void aWorkerRunsInTheModuleDirectoryWithTheTestClasspathAsItsClassPath(@TempDir Path temp) throws Exception {
        Path moduleDir = Files.createDirectories(temp.resolve("feature/arch"));
        Files.createDirectories(moduleDir.resolve("axiom-fixture-store"));
        Files.writeString(moduleDir.resolve("axiom-fixture-store/stored.rules"), "frozen\n");
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                moduleDir, null,
                List.of("-ea", "-Dfixture.jvm.arg=from jvmArgs", "-Xmx8g", "-javaagent:/nowhere/jacoco.jar"),
                List.of(), 0L, moduleDir.resolve("build/tmp/test"));
        Path manifest = manifest(temp, List.of(row(
                ":feature:arch", "testDebugUnitTest", temp, fixtureClasspath(), Map.of("fixture.task.property", "from the task"), launch)));

        // Launch details in the manifest mean forked workers, however small the selection is
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                LIKE_GRADLE + "#relativePathsResolveAgainstTheModuleDirectory",
                LIKE_GRADLE + "#testClassesAreOnTheApplicationClassPath",
                LIKE_GRADLE + "#assertionsAreEnabled",
                LIKE_GRADLE + "#systemPropertiesOfTheTaskAreRealJvmProperties",
                LIKE_GRADLE + "#jvmArgumentsOfTheTaskAreApplied",
                LIKE_GRADLE + "#axiomItselfIsNotVisibleToTests"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(6, s.passed());
    }

    @Test
    void aManifestOfAnOlderExportStillRunsInTheModuleDirectoryWhenForked(@TempDir Path temp) throws Exception {
        Path moduleDir = Files.createDirectories(temp.resolve("legacy"));
        Files.createDirectories(moduleDir.resolve("axiom-fixture-store"));
        Files.writeString(moduleDir.resolve("axiom-fixture-store/stored.rules"), "frozen\n");
        Path manifest = temp.resolve("m.tsv");
        // Six columns, as v0.3.2 wrote them: the module directory is Gradle's default working directory
        Files.writeString(manifest, ":legacy\ttest\t" + moduleDir + "\t" + fixtureClasspath() + "\t\t\n");
        forked(() -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                    LIKE_GRADLE + "#relativePathsResolveAgainstTheModuleDirectory",
                    LIKE_GRADLE + "#assertionsAreEnabled",
                    LIKE_GRADLE + "#testClassesAreOnTheApplicationClassPath"), null, 2);
            assertEquals(0, s.failed(), s.failures().toString());
            assertEquals(3, s.passed());
        });
    }

    @Test
    void theManifestCarriesHowGradleLaunchesTheTask(@TempDir Path temp) throws Exception {
        Path dir = Files.createDirectories(temp.resolve("classes/test"));
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                temp.resolve("work"), "/opt/jdk21/bin/java",
                List.of("-ea", "--add-opens=java.base/java.lang=ALL-UNNAMED", "-Dfile.encoding=UTF-8"),
                List.of(dir), 1L, temp.resolve("tmp"));
        Path manifest = temp.resolve("m.tsv");
        Files.writeString(manifest,
                ":app\ttestDebugUnitTest\t" + temp + "\t" + dir + "\t\t6g\t" + launch.encode() + "\n"
                        + ":old\ttest\t" + temp + "\t" + dir + "\t\t\n");
        Map<String, AxiomRunner.ModuleClasspath> read = AxiomRunner.readManifest(manifest);

        AxiomRunner.ModuleClasspath app = read.get(":app");
        assertEquals(launch, app.launch());
        assertEquals(temp.resolve("work"), app.workingDir());
        assertEquals(":app:testDebugUnitTest", app.taskPath());
        assertEquals("6g", app.maxHeap());
        assertEquals(AxiomRunner.Launch.NONE, read.get(":old").launch(), "manifests written by older exports still load");
        assertEquals(temp, read.get(":old").workingDir(), "Gradle's default working directory is the project directory");

        // Unknown keys of a newer export and unusable values are skipped, not fatal
        String odd = java.util.Base64.getEncoder().encodeToString(
                "futureKey=1\nforkEvery=many\nworkingDir=/w\nno equals sign\njvmArg=-ea\n".getBytes(StandardCharsets.UTF_8));
        AxiomRunner.Launch tolerant = AxiomRunner.Launch.decode(odd);
        assertEquals(Path.of("/w"), tolerant.workingDir());
        assertEquals(0L, tolerant.forkEvery());
        assertEquals(List.of("-ea"), tolerant.jvmArgs());
        assertEquals(AxiomRunner.Launch.NONE, AxiomRunner.Launch.decode("not base64 !!"));
    }

    // ---- Modules with several test tasks ---------------------------------------------------

    @Test
    void everyTestTaskOfAModuleIsKeptAndAClassInSeveralOfThemRunsInEach(@TempDir Path temp) throws Exception {
        // The same class name in two product flavors, with different tests in each
        Map<String, Boolean> free = new LinkedHashMap<>();
        free.put("shared", true);
        free.put("heightInTheFreeFlavor", true);
        Map<String, Boolean> paid = new LinkedHashMap<>();
        paid.put("shared", true);
        paid.put("heightInThePaidFlavor", true);
        Map<String, Boolean> only = new LinkedHashMap<>();
        only.put("paidOnly", true);
        Path freeDir = writeClasses(temp.resolve("free/classes/test"), Map.of(
                "fixture/ViewHeightTest", V032RegressionTest.V032Fixtures.testClass("fixture/ViewHeightTest", free)));
        Path paidDir = writeClasses(temp.resolve("paid/classes/test"), Map.of(
                "fixture/ViewHeightTest", V032RegressionTest.V032Fixtures.testClass("fixture/ViewHeightTest", paid),
                "fixture/PaidOnlyTest", V032RegressionTest.V032Fixtures.testClass("fixture/PaidOnlyTest", only)));
        Path manifest = manifest(temp, List.of(
                row(":app", "testFreeDebugUnitTest", temp, freeDir + File.pathSeparator + fixtureClasspath(), Map.of(), null),
                row(":app", "testPaidDebugUnitTest", temp, paidDir + File.pathSeparator + fixtureClasspath(), Map.of(), null),
                row(":lib", "test", temp, fixtureClasspath(), Map.of(), null)));

        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        assertEquals(Set.of(":app:testFreeDebugUnitTest", ":app:testPaidDebugUnitTest", ":lib"), rows.keySet(),
                "a project with several test tasks is keyed by task path, any other by project path");
        Map<String, List<AxiomRunner.ClassLocation>> index = AxiomRunner.indexTestClassRows(rows);
        assertEquals(2, index.get("fixture.ViewHeightTest").size());
        assertEquals(":app:testFreeDebugUnitTest", index.get("fixture.ViewHeightTest").get(0).moduleId(), "manifest order");
        assertEquals(1, index.get("fixture.PaidOnlyTest").size());

        List<String> ids = List.of(
                "fixture.ViewHeightTest#shared",
                "fixture.ViewHeightTest#heightInTheFreeFlavor",
                "fixture.ViewHeightTest#heightInThePaidFlavor",
                "fixture.PaidOnlyTest#paidOnly");
        for (boolean fork : new boolean[] {false, true}) {
            Runnable run = () -> {
                try {
                    AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 2);
                    assertEquals(0, s.failed(), () -> "no id may be 'not found' because its flavor's row was dropped: " + s.failures());
                    assertTrue(s.passed() >= 4, "every id ran: " + s.passed());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            if (fork) forked(run::run);
            else run.run();
        }

        // The Gradle filter names the task, and the task list has exactly the tasks with a selected test
        Set<String> toRun = new TreeSet<>(ids);
        AxiomMain.GradleFilter filter = AxiomMain.buildGradleFilterForRows(
                new AxiomMain.SelectionResult(Set.of(), toRun, Set.of(), Map.of(), toRun.size()), index);
        assertTrue(filter.lines().contains(":app:testFreeDebugUnitTest\tfixture.ViewHeightTest#shared"), filter.lines().toString());
        assertTrue(filter.lines().contains(":app:testPaidDebugUnitTest\tfixture.ViewHeightTest#shared"), filter.lines().toString());
        assertTrue(filter.lines().contains(":app:testPaidDebugUnitTest\tfixture.PaidOnlyTest#paidOnly"), filter.lines().toString());
        assertEquals(Set.of(":app:testFreeDebugUnitTest", ":app:testPaidDebugUnitTest"), filter.rows());
        assertEquals(0, filter.unlocatedTests());
    }

    /** Gradle scans only the classes a pattern names, and nobody runs the nested classes of a superclass by themselves. */
    @Test
    void aNestedClassOfASuperclassIsSelectedWithTheClassesThatInheritIt(@TempDir Path temp) throws Exception {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        for (String[] c : new String[][] {
                {"Contract", "java/lang/Object", "abstract"}, {"Contract$Shared", "java/lang/Object", ""},
                {"Middle", "fixture/Contract", "abstract"}, {"RateTableTest", "fixture/Middle", ""},
                {"PriceListTest", "java/lang/Object", ""}, {"PriceListTest$Empty", "fixture/Contract", ""},
                {"UnusedContract", "java/lang/Object", "abstract"}, {"UnusedContract$Shared", "java/lang/Object", ""},
                {"OtherTest", "java/lang/Object", ""}}) {
            var cw = new org.objectweb.asm.ClassWriter(0);
            int modifiers = c[2].isEmpty() ? 0 : org.objectweb.asm.Opcodes.ACC_ABSTRACT;
            cw.visit(org.objectweb.asm.Opcodes.V17, modifiers, "fixture/" + c[0], null, c[1], null);
            String nested = switch (c[0].replaceAll("[$].*", "")) {
                case "Contract", "UnusedContract" -> "Shared";
                case "PriceListTest" -> "Empty";
                default -> null;
            };
            if (nested != null) {
                String outer = "fixture/" + c[0].replaceAll("[$].*", "");
                cw.visitInnerClass(outer + "$" + nested, outer, nested, 0);
            }
            cw.visitMethod(org.objectweb.asm.Opcodes.ACC_ABSTRACT, "price", "()V", null, null).visitEnd();
            cw.visitEnd();
            classes.put("fixture/" + c[0], cw.toByteArray());
        }
        Path dir = writeClasses(temp.resolve("classes/test"), classes);
        var index = AxiomRunner.indexTestClassRows(AxiomRunner.readManifest(
                manifest(temp, List.of(row(":app", "test", temp, dir.toString(), Map.of(), null)))));
        for (var expected : Map.of(
                "fixture.Contract$Shared#price", List.of(":app\tfixture.Contract$Shared#price",
                        "#helper\t:app\tfixture.PriceListTest", ":app\tfixture.PriceListTest",
                        "#helper\t:app\tfixture.RateTableTest", ":app\tfixture.RateTableTest"),
                "fixture.UnusedContract$Shared#price", List.of(":app\tfixture.UnusedContract$Shared#price"),
                "fixture.PriceListTest$Empty#price", List.of(":app\tfixture.PriceListTest$Empty#price")).entrySet()) {
            Set<String> toRun = Set.of(expected.getKey());
            var filter = AxiomMain.buildGradleFilterForRows(
                    new AxiomMain.SelectionResult(Set.of(), toRun, Set.of(), Map.of(), 1), index);
            assertEquals(expected.getValue(), filter.lines());
        }
    }

    @Test
    void aManifestThatWasAppendedToTwiceUsesTheLatestRowOfEachTask(@TempDir Path temp) throws Exception {
        Path oldDir = Files.createDirectories(temp.resolve("old/test"));
        Path newDir = Files.createDirectories(temp.resolve("new/test"));
        Path manifest = temp.resolve("m.tsv");
        Files.writeString(manifest,
                ":app\ttest\t" + temp + "\t" + oldDir + "\n" + ":app\ttest\t" + temp + "\t" + newDir + "\n");
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        assertEquals(Set.of(":app"), rows.keySet(), "the same task twice is one row, not two test tasks");
        assertEquals(List.of(newDir.toString()), rows.get(":app").rawEntries());
    }

    // ---- Requested names that are not in their class any more ------------------------------

    @Test
    void aNameThatWasRenamedOrRemovedIsCoveredByRunningTheRestOfItsClass(@TempDir Path temp) throws Exception {
        // The golden store still has `oldName`; the PR under test renamed it to `newName`
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("kept", true);
        methods.put("newName", true);
        Path classes = writeClasses(temp.resolve("classes/test"), Map.of(
                "fixture/StacksViewModelTest", V032RegressionTest.V032Fixtures.testClass("fixture/StacksViewModelTest", methods)));
        Path manifest = manifest(temp, List.of(
                row(":more", "test", temp, classes + File.pathSeparator + fixtureClasspath(), Map.of(), null)));

        for (boolean fork : new boolean[] {false, true}) {
            AxiomRunner.RunSummary[] out = new AxiomRunner.RunSummary[1];
            ThrowingRunnable run = () -> out[0] = AxiomRunner.run(manifest, List.of(
                    "fixture.StacksViewModelTest#kept", "fixture.StacksViewModelTest#oldName"), null, 1);
            if (fork) forked(run);
            else run.run();
            AxiomRunner.RunSummary s = out[0];
            assertEquals(0, s.failed(), () -> "a renamed test is not a failure: " + s.failures());
            assertEquals(2, s.passed());
            assertEquals(1, s.notes().size(), s.notes().toString());
            assertTrue(s.notes().get(0).contains("[oldName]") && s.notes().get(0).contains("were run instead"), s.notes().toString());
        }
    }

    @Test
    void aFailureInTheRestOfTheClassFailsTheNameItStandsInFor(@TempDir Path temp) throws Exception {
        Map<String, Boolean> methods = new LinkedHashMap<>();
        methods.put("kept", true);
        methods.put("renamedAndNowBroken", false);
        Path classes = writeClasses(temp.resolve("classes/test"), Map.of(
                "fixture/RenamedBrokenTest", V032RegressionTest.V032Fixtures.testClass("fixture/RenamedBrokenTest", methods)));
        Path manifest = manifest(temp, List.of(
                row(":more", "test", temp, classes + File.pathSeparator + fixtureClasspath(), Map.of(), null)));
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                "fixture.RenamedBrokenTest#kept", "fixture.RenamedBrokenTest#oldName"), null, 1);
        assertEquals(1, s.failed(), "whatever replaced the name must not be able to fail unseen");
        assertEquals(1, s.passed());
        assertTrue(s.failures().get(0).startsWith("fixture.RenamedBrokenTest#oldName -> "), s.failures().toString());
        assertTrue(s.failures().get(0).contains("renamedAndNowBroken") && s.failures().get(0).contains("boom"), s.failures().toString());
    }

    @Test
    void aClassWithNoTestsAtAllStillFailsClosed(@TempDir Path temp) throws Exception {
        // JUnit 4 is on the classpath but the class has nothing to run: nothing can stand in
        Path classes = writeClasses(temp.resolve("classes/test"), Map.of(
                "fixture/EmptyTest", V032RegressionTest.V032Fixtures.testClass("fixture/EmptyTest", Map.of())));
        Path manifest = manifest(temp, List.of(
                row(":more", "test", temp, classes + File.pathSeparator + fixtureClasspath(), Map.of(), null)));
        forked(() -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of("fixture.EmptyTest#gone"), null, 1);
            assertEquals(1, s.failed(), "a requested test must never pass without any test having run");
            assertEquals(0, s.passed());
        });
    }

    @Test
    void aJUnitParamsNameThatIsGoneIsCheckedByTheRestOfItsClass(@TempDir Path temp) throws Exception {
        Path manifest = V032RegressionTest.fixtureManifest(temp);
        // The fixture has rows that fail on purpose, so standing in for a name that is gone must fail too
        AxiomRunner.RunSummary stale = AxiomRunner.run(manifest, List.of(PARAMS + "#sum of 9 and 9 is 18"), null, 1);
        assertEquals(1, stale.failed());
        assertTrue(stale.failures().get(0).contains("its other tests were run instead and one failed"), stale.failures().toString());
    }

    @Test
    void aClassWhoseTestsExistOnlyThroughItsRunnerAndAJUnit3ClassRunAsJUnit4(@TempDir Path temp) throws Exception {
        // v0.3.2 called these methods by reflection: NoSuchMethodException for a runner's rule,
        // a NullPointerException for a JUnit 3 test that never got its setUp()
        Path manifest = V032RegressionTest.fixtureManifest(temp);
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                "dev.axiom.fixtures.RunWithOnlyFixture#rule_one",
                "dev.axiom.fixtures.RunWithOnlyFixture#rule_two",
                "dev.axiom.fixtures.Junit3Fixture#testNeedsSetUp"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(3, s.passed());
    }

    @Test
    void aCustomRunnerCanRunWithoutKnowingItsChildNames(@TempDir Path temp) throws Exception {
        Path manifest = V032RegressionTest.fixtureManifest(temp);
        var result = AxiomRunner.run(manifest, List.of("dev.axiom.fixtures.RunWithOnlyFixture"), null, 1);
        assertEquals(0, result.failed(), result.failures().toString());
        assertEquals(1, result.passed());
    }

    @Test
    void theSameProjectPathInTwoBuildsOfACompositeIsTwoRows(@TempDir Path temp) throws Exception {
        Path a = writeClasses(temp.resolve("featureA/impl/build/classes/java/test"), Map.of("a/ATest", new byte[] {1}));
        Path b = writeClasses(temp.resolve("featureB/impl/build/classes/java/test"), Map.of("b/BTest", new byte[] {1}));
        Path manifest = manifest(temp, List.of(
                row(":impl", "test", temp.resolve("featureA/impl"), a.toString(), Map.of(), null),
                row(":impl", "test", temp.resolve("featureB/impl"), b.toString(), Map.of(), null)));
        Map<String, AxiomRunner.ModuleClasspath> rows = AxiomRunner.readManifest(manifest);
        assertEquals(2, rows.size(), "v0.3.2 kept the last row and reported featureA's tests as on no classpath: " + rows.keySet());
        Map<String, List<AxiomRunner.ClassLocation>> index = AxiomRunner.indexTestClassRows(rows);
        String keyA = index.get("a.ATest").get(0).moduleId();
        String keyB = index.get("b.BTest").get(0).moduleId();
        assertTrue(!keyA.equals(keyB), keyA);
        // Inside its own build each is still ":impl", which is what the Gradle filter compares with
        assertEquals(":impl", AxiomRunner.gradlePathOfKey(keyA));
        assertEquals(":impl", AxiomRunner.gradlePathOfKey(keyB));
        assertEquals(":app:testFreeDebugUnitTest", AxiomRunner.gradlePathOfKey(":app:testFreeDebugUnitTest"));
    }

    @Test
    void classesOfAChunkRunInTheOrderOfGradlesScan() {
        List<String> classes = new ArrayList<>(List.of(
                "q.DTest", "p.M.FTest", "p.ZTest", "p.NestTest", "p.M.BTest", "p.NestTest$Inner", "p.ATest", "p.CTest", "p.ETest"));
        classes.sort(AxiomRunner.GRADLE_SCAN_ORDER);
        // Observed with Gradle 8.14.2 and 9.9.3: files before sub-packages, '$' before the '.' of ".class"
        assertEquals(List.of(
                "p.ATest", "p.CTest", "p.ETest", "p.NestTest$Inner", "p.NestTest", "p.ZTest", "p.M.BTest", "p.M.FTest", "q.DTest"),
                classes);
    }

    @Test
    void aUniqueIdOfATestThatOnlyExistsWhileTestsRunSelectsWhatProducesIt() {
        assertEquals("[engine:junit-jupiter]/[class:a.T]/[test-factory:fromFiles()]",
                TestExecution.staticUniqueId("[engine:junit-jupiter]/[class:a.T]/[test-factory:fromFiles()]/[dynamic-test:#3]"));
        assertEquals("[engine:junit-jupiter]/[class:a.T]/[test-template:p(int)]",
                TestExecution.staticUniqueId("[engine:junit-jupiter]/[class:a.T]/[test-template:p(int)]/[test-template-invocation:#1]"));
        String plain = "[engine:junit-vintage]/[runner:a.T]/[test:height is 48(a.T)]";
        assertEquals(plain, TestExecution.staticUniqueId(plain));
    }

    // ---- Classes that only fail after other classes ----------------------------------------

    @Test
    void passingAloneDoesNotEraseTheSharedFailure(@TempDir Path temp) throws Exception {
        Path manifest = V032RegressionTest.fixtureManifest(temp);
        List<String> ids = List.of(
                POLLUTER + "#leavesStateBehind",
                VICTIM + "#needsACleanJvm",
                VICTIM + "#alwaysPasses",
                VICTIM + "#failsEvenAlone");
        forked(() -> {
            AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 1);
            assertEquals(1, s.failed(), s.failures().toString());
            assertEquals(3, s.passed());
            assertTrue(s.failures().get(0).startsWith(VICTIM + "#needsACleanJvm -> "));
            assertTrue(s.notes().stream().anyMatch(n -> n.startsWith(VICTIM) && n.contains("passed when run alone")),
                    s.notes().toString());
        });

        // With retries switched off the first result stands
        System.setProperty("axiom.runner.isolated.retries", "0");
        try {
            forked(() -> {
                AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 1);
                assertEquals(1, s.failed(), s.failures().toString());
                assertEquals(3, s.passed());
            });
        } finally {
            System.clearProperty("axiom.runner.isolated.retries");
        }
    }

    @Test
    void bothOriginalFailuresCountWhenOnlyOneRepeats(@TempDir Path temp) throws Exception {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                null, null, List.of("-ea", "-Dfixture.really.broken=true"), List.of(), 0L, null);
        Path manifest = manifest(temp, List.of(row(":fixture", "test", temp, fixtureClasspath(), Map.of(), launch)));
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                POLLUTER + "#leavesStateBehind",
                VICTIM + "#needsACleanJvm",
                VICTIM + "#failsEvenAlone"), null, 1);
        assertEquals(2, s.failed(), s.failures().toString());
        assertEquals(1, s.passed());
        assertEquals(2, s.failures().size());
        assertTrue(s.failures().stream().anyMatch(f -> f.startsWith(VICTIM + "#needsACleanJvm -> ")
                && f.contains("not reproduced alone")), s.failures().toString());
        assertTrue(s.failures().stream().anyMatch(f -> f.startsWith(VICTIM + "#failsEvenAlone -> ")
                && f.contains("and again alone")), s.failures().toString());
    }

    @Test
    void aTaskWithForkEveryGetsAsManyJvmsAsGradleGivesIt(@TempDir Path temp) throws Exception {
        AxiomRunner.Launch launch = new AxiomRunner.Launch(null, null, List.of("-ea"), List.of(), 1L, null);
        Path manifest = manifest(temp, List.of(row(":fixture", "test", temp, fixtureClasspath(), Map.of(), launch)));
        AxiomRunner.RunSummary s = AxiomRunner.run(manifest, List.of(
                POLLUTER + "#leavesStateBehind", VICTIM + "#needsACleanJvm"), null, 1);
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(2, s.passed());
        assertTrue(s.notes().isEmpty(), "forkEvery=1 gives every class its own JVM, so nothing had to be run again: " + s.notes());
    }

    @Test
    void aWorkerWhoseTestsLeftThreadsBehindStillExitsAtOnceAndInOrder(@TempDir Path temp) throws Exception {
        Path marker = temp.resolve("exit-marker.txt");
        AxiomRunner.Launch launch = new AxiomRunner.Launch(
                null, null, List.of("-ea", "-Dfixture.exit.marker=" + marker), List.of(), 0L, null);
        Path manifest = manifest(temp, List.of(row(":fixture", "test", temp, fixtureClasspath(), Map.of(), launch)));
        long t0 = System.nanoTime();
        AxiomRunner.RunSummary s = AxiomRunner.run(
                manifest, List.of("dev.axiom.fixtures.ThreadLeakingFixture#leavesAThreadRunning"), null, 1);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(0, s.failed(), s.failures().toString());
        assertEquals(1, s.passed());
        // Gradle ends a test worker with System.exit: shutdown hooks run and a thread a test
        // left behind does not keep the JVM. A worker that had to be killed leaves no marker.
        assertTrue(Files.exists(marker), "the worker was killed instead of exiting (after " + ms + " ms)");
    }

    // ---- Memory ----------------------------------------------------------------------------

    @Test
    void sizingLeavesRoomForBuildDaemonsThatCanStillGrow(@TempDir Path temp) throws Exception {
        long gib = 1024L * 1024L * 1024L;
        Path proc = temp.resolve("proc");
        Files.createDirectories(proc.resolve("4242"));
        Files.writeString(proc.resolve("4242/status"), "Name:\tjava\nVmRSS:\t 6291456 kB\n");

        AxiomRunner.BuildDaemon gradle = AxiomRunner.describeBuildDaemon(4242L, new String[] {
            "-Xmx16g", "-Dfile.encoding=UTF-8", "-cp", "gradle-daemon-main.jar",
            "org.gradle.launcher.daemon.bootstrap.GradleDaemon", "9.7.1"
        }, proc);
        assertNotNull(gradle);
        assertEquals("Gradle daemon", gradle.kind());
        assertEquals(16 * gib, gradle.maxHeapBytes());
        assertEquals(6 * gib, gradle.rssBytes());
        assertNull(AxiomRunner.describeBuildDaemon(1L, new String[] {"-Xmx1g", "com.example.Main"}, proc));
        AxiomRunner.BuildDaemon kotlin = AxiomRunner.describeBuildDaemon(
                7L, new String[] {"org.jetbrains.kotlin.daemon.KotlinCompileDaemon"}, proc);
        assertEquals(-1L, kotlin.maxHeapBytes());

        // 16g heap (+25% outside it) minus the 6g it holds; unknown numbers count as nothing
        assertEquals(14 * gib, AxiomRunner.daemonGrowthBytes(List.of(gradle, kotlin)));

        long home = (long) (17.6 * gib);
        long base = AxiomRunner.defaultMemoryReserve(home);
        assertEquals(base, AxiomRunner.reserveWithDaemons(home, 0L), "idle daemons that cannot grow change nothing");
        assertEquals(2 * base, AxiomRunner.reserveWithDaemons(home, 14 * gib), "never more than doubled");
        assertEquals(base + gib, AxiomRunner.reserveWithDaemons(home, gib));
        assertEquals(2 * gib, AxiomRunner.reserveWithDaemons(4 * gib, 14 * gib), "never more than half of what is available");
        // The trial runner: 9 workers without the allowance, fewer with it
        int withDaemons = AxiomRunner.sizeWorkers(15, home, null, null, AxiomRunner.reserveWithDaemons(home, 14 * gib), null).workers();
        assertTrue(withDaemons < AxiomRunner.sizeWorkers(15, home, null, null).workers(), "workers: " + withDaemons);
    }

    @Test
    void whenMemoryRunsLowWorkersAreTakenOutAndEveryTestStillRunsOnce(@TempDir Path temp) throws Exception {
        // Four test tasks with the same classes, so four workers are busy for about five seconds each
        List<String> rows = new ArrayList<>();
        for (int i = 1; i <= 4; i++) rows.add(row(":m" + i, "test", temp, fixtureClasspath(), Map.of(), null));
        Path manifest = manifest(temp, rows);
        List<String> ids = new ArrayList<>();
        for (String cls : List.of("SlowFixture", "SlowFixture$Two", "SlowFixture$Three", "SlowFixture$Four")) {
            for (String m : List.of("first", "second", "third")) ids.add("dev.axiom.fixtures." + cls + "#" + m);
        }
        long gib = 1024L * 1024L * 1024L;
        long[] firstCall = {0};
        // Plenty at the start, nearly nothing for a while (another process took it), then plenty again
        dev.axiom.runner.RunnerTestHooks.memoryProbe(() -> {
            long now = System.nanoTime();
            if (firstCall[0] == 0) firstCall[0] = now;
            long ms = (now - firstCall[0]) / 1_000_000L;
            return ms >= 1_500L && ms < 3_000L ? 100L * 1024L * 1024L : 8 * gib;
        });
        try {
            String err = capturingStderr(() -> forked(() -> assertTimeoutPreemptively(Duration.ofSeconds(180), () -> {
                AxiomRunner.RunSummary s = AxiomRunner.run(manifest, ids, null, 4);
                assertEquals(0, s.failed(), () -> "a worker stopped for memory is not a test failure: " + s.failures());
                assertEquals(48, s.passed(), "every test of every task is counted exactly once");
            })));
            assertTrue(err.contains("stopped one worker now"), err);
            assertTrue(err.contains("free again"), err);
            assertFalse(err.contains("Worker JVM died"), "a worker that was stopped on purpose did not crash: " + err);
        } finally {
            dev.axiom.runner.RunnerTestHooks.memoryProbe(null);
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void forked(ThrowingRunnable body) throws Exception {
        System.setProperty("axiom.runner.forked", "true");
        try {
            body.run();
        } finally {
            System.clearProperty("axiom.runner.forked");
        }
    }

    private static String capturingStderr(ThrowingRunnable body) throws Exception {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            body.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    /** This JVM's test classpath (JUnit, the fixtures), minus Axiom's own classes. */
    static String fixtureClasspath() {
        List<String> cp = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            String norm = entry.replace('\\', '/');
            boolean axiomMain = norm.contains("/axiom-boot/")
                    || norm.contains("/axiom-agent/build/classes/java/main")
                    || norm.contains("/axiom-agent/build/resources/main")
                    || norm.contains("/axiom-agent/build/libs/");
            if (!axiomMain && !entry.isBlank()) cp.add(entry);
        }
        return String.join(File.pathSeparator, cp);
    }

    private static Path writeClasses(Path dir, Map<String, byte[]> classes) throws Exception {
        for (Map.Entry<String, byte[]> e : classes.entrySet()) {
            Path out = dir.resolve(e.getKey() + ".class");
            Files.createDirectories(out.getParent());
            Files.write(out, e.getValue());
        }
        return dir;
    }

    private static String row(
            String module, String task, Path moduleDir, String classpath, Map<String, String> sysProps, AxiomRunner.Launch launch) {
        return module + "\t" + task + "\t" + moduleDir + "\t" + classpath + "\t"
                + AxiomRunner.encodeSystemProperties(sysProps) + "\t" + "\t" + (launch == null ? "" : launch.encode());
    }

    private static Path manifest(Path temp, List<String> rows) throws Exception {
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, String.join("\n", rows) + "\n", StandardCharsets.UTF_8);
        return manifest;
    }
}
