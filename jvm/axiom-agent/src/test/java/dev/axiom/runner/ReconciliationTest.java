package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Issue #23: the number of requested ids could not be squared with the number of tests the
 * runner reported. The JUnit Platform left skipped and aborted tests out of its counts and
 * dropped a requested method it did not discover without a word, JUnit 4 counted ignored tests
 * as passed, and nothing said which id went where. Every requested id now has an outcome.
 */
class ReconciliationTest {

    private static final String PKG = "dev.axiom.fixtures.reconcile.";
    private static final String JUPITER = PKG + "JupiterOutcomesFixture";
    private static final String PARTLY = PKG + "PartlyDiscoveredFixture";
    private static final String DISABLED_CLASS = PKG + "DisabledJupiterClassFixture";
    private static final String AFTER_ALL = PKG + "AfterAllFailsFixture";
    private static final String BEFORE_ALL = PKG + "BeforeAllFailsFixture";
    private static final String JUNIT4 = PKG + "Junit4OutcomesFixture";
    private static final String IGNORED_CLASS = PKG + "IgnoredJunit4ClassFixture";

    // ---- What one class run gives, per requested test --------------------------------------

    @Test
    void everyJupiterOutcomeIsToldApartAndCountedOncePerRequestedTest() {
        TestExecution.ClassResult r = runClass(JUPITER,
                "passes", "disabled", "aborts", "parameterized", "factory", "fails");
        assertEquals(List.of(
                        new TestExecution.Outcome(TestExecution.PASSED, 1),
                        new TestExecution.Outcome(TestExecution.SKIPPED, 0),
                        new TestExecution.Outcome(TestExecution.ABORTED, 1),
                        new TestExecution.Outcome(TestExecution.PASSED, 3),
                        new TestExecution.Outcome(TestExecution.PASSED, 2),
                        new TestExecution.Outcome(TestExecution.FAILED, 1)),
                r.outcomes(), r.failures().toString());
        // One per requested test, not one per invocation: 3 + 2 + 1 + 1 + 1 executions, 6 requested
        assertEquals(3, r.passed());
        assertEquals(1, r.failed());
        assertEquals(2, r.skipped(), "@Disabled and a failed assumption are skipped, not missing");
        assertEquals(6, r.passed() + r.failed() + r.skipped());
        assertTrue(r.failures().stream().anyMatch(f -> f.contains("fails on purpose")), r.failures().toString());
    }

    @Test
    void aMethodThePlatformDoesNotDiscoverIsCoveredByItsClassInsteadOfDropped() {
        // Before: first and second ran, wasATest (no @Test any more) vanished from the counts
        TestExecution.ClassResult r = runClass(PARTLY, "first", "second", "wasATest");
        assertEquals(TestExecution.PASSED, r.outcomes().get(0).kind());
        assertEquals(TestExecution.PASSED, r.outcomes().get(1).kind());
        // Both tests of the class were asked for by name, so nothing else ran in its place
        assertEquals(new TestExecution.Outcome(TestExecution.CLASS, 0), r.outcomes().get(2));
        assertEquals(3, r.passed(), r.failures().toString());
        assertEquals(0, r.failed());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains(TestExecution.GONE_MARKER) && n.contains("wasATest")),
                r.notes().toString());
    }

    @Test
    void aClassThatIsDisabledAsAWholeIsSkippedAndDoesNotFail() {
        TestExecution.ClassResult r = runClass(DISABLED_CLASS, "one", "two");
        assertEquals(0, r.failed(), r.failures().toString());
        assertEquals(2, r.skipped());
        assertEquals(List.of(TestExecution.SKIPPED, TestExecution.SKIPPED), kinds(r));
    }

    @Test
    void aFailureOfTheClassAroundARequestedTestFailsIt() {
        TestExecution.ClassResult after = runClass(AFTER_ALL, "passes");
        assertEquals(List.of(TestExecution.FAILED), kinds(after), "@AfterAll failed: Gradle fails the task");
        assertEquals(1, after.failed());
        assertTrue(after.failures().stream().anyMatch(f -> f.contains("@AfterAll fails on purpose")), after.failures().toString());

        TestExecution.ClassResult before = runClass(BEFORE_ALL, "neverRuns");
        assertEquals(new TestExecution.Outcome(TestExecution.FAILED, 0), before.outcomes().get(0));
        assertEquals(1, before.failed());
    }

    abstract static class InheritedFixture {
        @org.junit.jupiter.api.Nested
        class Shared {
            @Test
            void one() {}

            @org.junit.jupiter.params.ParameterizedTest
            @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
            void rows(int row) {}
        }
    }

    /** A JUnit 4 class that also inherits a Jupiter nested class: Gradle runs it on both engines. */
    public static class MixedHeirFixture extends InheritedFixture {
        @org.junit.Test
        public void one() {
            throw new AssertionError("not the test that is asked for");
        }
    }

    @Test
    void anInheritedNestedTestRunsInTheClassThatInheritsItAndKeepsItsId() {
        String nested = InheritedFixture.class.getName() + "$Shared";
        String host = MixedHeirFixture.class.getName();
        for (String method : List.of("one", "rows", "rows[2]")) {
            var request = TestExecution.Requested.parseRequest(host + ">" + nested + "#" + method);
            assertEquals(host, request.className());
            assertEquals(nested + "#" + method, request.id());
            assertEquals(host + ">" + nested + "#" + method, request.request());
            TestExecution.ClassResult r = TestExecution.runClass(loader(), host, List.of(request));
            assertEquals(List.of(new TestExecution.Outcome(TestExecution.PASSED, method.equals("one") ? 1 : 2)),
                    r.outcomes(), r.failures().toString());
        }
        // A Kotlin name can hold the character that separates the two
        assertNull(TestExecution.Requested.parseRequest("a.RateTest#a>b.C#d").nestedClass());
    }

    @Test
    void uniqueIdsOfInvocationsAndStaleUniqueIdsGetAnOutcome() {
        String clsId = "[engine:junit-jupiter]/[class:" + JUPITER + "]";
        TestExecution.ClassResult r = TestExecution.runClass(loader(), JUPITER, List.of(
                TestExecution.parse(clsId + "/[test-template:parameterized(int)]/[test-template-invocation:#2]"),
                TestExecution.parse(clsId + "/[method:passes()]"),
                TestExecution.parse(clsId + "/[method:renamedLongAgo()]")));
        assertEquals(new TestExecution.Outcome(TestExecution.PASSED, 3), r.outcomes().get(0), "what produces #2 runs: " + r.outcomes() + r.failures() + r.notes());
        assertEquals(TestExecution.PASSED, r.outcomes().get(1).kind());
        // The stale id runs the class, where `fails` fails: the name it stands for fails too
        assertEquals(TestExecution.FAILED, r.outcomes().get(2).kind());
        assertEquals(2, r.passed());
        assertEquals(1, r.failed());
    }

    @Test
    void junit4IgnoredAndAssumptionStoppedTestsAreSkippedNotPassed() {
        TestExecution.ClassResult r = runClass(JUNIT4, "passes", "ignored", "assumes");
        assertEquals(List.of(TestExecution.PASSED, TestExecution.SKIPPED, TestExecution.ABORTED), kinds(r));
        assertEquals(1, r.passed());
        assertEquals(2, r.skipped());
        assertEquals(0, r.failed(), r.failures().toString());

        TestExecution.ClassResult ignoredClass = runClass(IGNORED_CLASS, "one");
        assertEquals(List.of(TestExecution.SKIPPED), kinds(ignoredClass));
        assertEquals(0, ignoredClass.failed());
    }

    // ---- What the review of #23 found ------------------------------------------------------

    @Test
    void aGoneNameWithAParenthesisIsNotTakenForAnotherMethodThatItStartsWith() {
        // A Kotlin backtick name may contain "("; its prefix "first" is a different, passing test
        TestExecution.ClassResult r = runClass(PARTLY, "first(null) throws");
        assertEquals(TestExecution.CLASS, r.outcomes().get(0).kind(), "the class runs in its place: " + r.notes());
    }

    @Test
    void anAssumptionInBeforeAllAbortsEveryRequestIncludingAGoneName() {
        TestExecution.ClassResult r = runClass(PKG + "BeforeAllAbortsFixture", "first", "renamedLongAgo");
        assertEquals(List.of(TestExecution.ABORTED, TestExecution.ABORTED), kinds(r), r.failures().toString());
        assertEquals(0, r.failed());
        assertEquals(2, r.skipped());
    }

    @Test
    void aDefaultTestMethodOfAnInterfaceIsFoundAndGetsItsOwnOutcome() {
        TestExecution.ClassResult r = runClass(PKG + "InterfaceDefaultFixture", "contractHolds");
        assertEquals(List.of(TestExecution.PASSED), kinds(r), r.failures() + " " + r.notes());
        assertEquals(0, r.failed());
    }

    @Test
    void aDisabledTemplateOrAnEmptyFactoryAskedForAloneDoesNotFailClosed() {
        assertEquals(List.of(TestExecution.SKIPPED), kinds(runClass(JUPITER, "disabledParameterized")));
        TestExecution.ClassResult empty = runClass(JUPITER, "emptyFactory");
        assertEquals(new TestExecution.Outcome(TestExecution.PASSED, 0), empty.outcomes().get(0), empty.failures().toString());
    }

    @Test
    void junit4RunsThatAllStopOnAnAssumptionAreAbortedAndIgnoredStandInsAreSkipped() {
        TestExecution.ClassResult r = runClass(PKG + "Junit4RowsFixture", "assumes[x]", "ignored[5]");
        assertEquals(List.of(TestExecution.ABORTED, TestExecution.SKIPPED), kinds(r), r.failures().toString());
        assertEquals(0, r.passed());
        assertEquals(0, r.failed());
    }

    // ---- What the second review found ----------------------------------------------------

    @Test
    void aGoneNameWhoseOnlyStandInAbortedIsAbortedNotCovered() {
        TestExecution.ClassResult r = runClass(PKG + "AbortingStandInFixture", "renamedFrom");
        assertEquals(List.of(TestExecution.ABORTED), kinds(r), r.notes().toString());
        assertEquals(0, r.passed());
        assertEquals(1, r.skipped());
    }

    @Test
    void aFailedFactoryThatWasAskedForDoesNotAlsoFailAGoneName() {
        TestExecution.ClassResult r = runClass(PKG + "FactoryThrowsFixture", "factory", "goneName");
        assertEquals(List.of(TestExecution.FAILED, TestExecution.CLASS), kinds(r), r.failures().toString());
        assertEquals(1, r.failed());
        // Not asked for, the failed factory stands in for the gone name and fails it
        TestExecution.ClassResult standIn = runClass(PKG + "FactoryThrowsFixture", "other", "goneName");
        assertEquals(List.of(TestExecution.PASSED, TestExecution.FAILED), kinds(standIn), standIn.failures().toString());
    }

    @Test
    void withoutTheLauncherAFailedTestStaysFailedWhenAfterEachAborts() {
        // A loader that hides the JUnit Platform launcher and JUnit 4 takes the direct Jupiter path
        String cls = PKG + "AfterEachAbortsFixture";
        TestExecution.ClassResult r = TestExecution.runClass(noLauncher(), cls, List.of(TestExecution.parse(cls + "#fails")));
        assertEquals(List.of(TestExecution.FAILED), kinds(r), r.failures().toString());
        assertTrue(r.failures().toString().contains("the real failure"), r.failures().toString());
        // Through the Platform the same class fails the same way
        assertEquals(List.of(TestExecution.FAILED), kinds(runClass(cls, "fails")));
    }

    // ---- What the third review found -----------------------------------------------------

    @Test
    void aJupiterTestInAClassWithJunit4TestsRunsOnThePlatformAndItsFailureCounts() {
        TestExecution.ClassResult modern = runClass(PKG + "MixedEnginesFixture", "modern");
        assertEquals(List.of(TestExecution.FAILED), kinds(modern), modern.notes().toString());
        TestExecution.ClassResult both = runClass(PKG + "MixedEnginesFixture", "legacy", "modern");
        assertEquals(List.of(TestExecution.PASSED, TestExecution.FAILED), kinds(both), both.notes().toString());
        assertEquals(1, both.passed());
        assertEquals(1, both.failed());
        TestExecution.ClassResult inherited = runClass(PKG + "JupiterOnJunit4BaseFixture", "sub");
        assertEquals(List.of(TestExecution.FAILED), kinds(inherited), inherited.notes().toString());
        TestExecution.ClassResult base = runClass(PKG + "JupiterOnJunit4BaseFixture", "baseLegacy");
        assertEquals(List.of(TestExecution.PASSED), kinds(base), base.failures().toString());
    }

    @Test
    void withoutTheLauncherAFailureInAfterEachAfterAnAbortFailsTheTest() {
        String cls = PKG + "AbortThenAfterEachFailsFixture";
        TestExecution.ClassResult r = TestExecution.runClass(noLauncher(), cls, List.of(TestExecution.parse(cls + "#aborts")));
        assertEquals(List.of(TestExecution.FAILED), kinds(r), r.failures().toString());
        assertEquals(List.of(TestExecution.FAILED), kinds(runClass(cls, "aborts")));
    }

    @Test
    void aGoneNameWhoseClassHasOnlyRequestedTestsComesToWhatTheyCameTo() {
        TestExecution.ClassResult jupiter = runClass(PKG + "OnlyTestFailsFixture", "renamedTo", "renamedFrom");
        assertEquals(List.of(TestExecution.FAILED, TestExecution.FAILED), kinds(jupiter), jupiter.notes().toString());
        assertEquals(0, jupiter.passed());
        TestExecution.ClassResult junit4 = runClass(PKG + "Junit4OnlyTestFailsFixture", "renamedTo", "renamedFrom");
        assertEquals(List.of(TestExecution.FAILED, TestExecution.FAILED), kinds(junit4), junit4.notes().toString());
        assertEquals(0, junit4.passed());
        TestExecution.ClassResult aborted = runClass(PKG + "AbortingStandInFixture", "renamedTo", "renamedFrom");
        assertEquals(List.of(TestExecution.ABORTED, TestExecution.ABORTED), kinds(aborted), aborted.notes().toString());
    }

    @Test
    void aJunit4GoneNameIsNotCoveredByTestsThatWereIgnoredOrStoppedByAnAssumption() {
        TestExecution.ClassResult r = runClass(PKG + "Junit4NothingPassesFixture", "renamedFrom");
        assertEquals(List.of(TestExecution.ABORTED), kinds(r), r.notes().toString());
        assertEquals(0, r.passed());
        assertEquals(1, r.skipped());
    }

    // ---- What the fourth review found ----------------------------------------------------

    @Test
    void withTheVintageEngineTheJupiterHalfOfAClassAddsNoFailureOfItsOwn() throws Exception {
        String vintage = System.getProperty("axiom.test.vintageEngine");
        assertNotNull(vintage, "the build passes the vintage engine's jar");
        List<java.net.URL> urls = new ArrayList<>();
        for (String entry : (fixtureClasspath() + File.pathSeparator + vintage).split(File.pathSeparator)) {
            if (!entry.isBlank()) urls.add(new File(entry).toURI().toURL());
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (java.net.URLClassLoader withVintage = new java.net.URLClassLoader(
                urls.toArray(new java.net.URL[0]), ClassLoader.getPlatformClassLoader())) {
            Thread.currentThread().setContextClassLoader(withVintage);
            String pass = PKG + "MixedEnginesPassFixture";
            TestExecution.ClassResult modern = TestExecution.runClass(withVintage, pass, List.of(TestExecution.parse(pass + "#modern")));
            assertEquals(List.of(TestExecution.PASSED), kinds(modern), modern.failures().toString());
            assertEquals(0, modern.failed(), modern.failures().toString());
            String mixed = PKG + "MixedEnginesFixture";
            TestExecution.ClassResult both = TestExecution.runClass(withVintage, mixed,
                    List.of(TestExecution.parse(mixed + "#legacy"), TestExecution.parse(mixed + "#modern")));
            assertEquals(List.of(TestExecution.PASSED, TestExecution.FAILED), kinds(both), both.failures().toString());
            assertEquals(1, both.failed(), both.failures().toString());
            String overload = PKG + "OverloadAcrossEnginesFixture";
            TestExecution.ClassResult foo = TestExecution.runClass(withVintage, overload, List.of(TestExecution.parse(overload + "#foo")));
            assertEquals(List.of(TestExecution.FAILED), kinds(foo), foo.failures().toString());
            assertEquals(1, foo.failed(), foo.failures().toString());
        } finally {
            TestExecution.forget(null);
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void aNameThatBothEnginesHaveFailsIfEitherOfItsTestsFails() {
        TestExecution.ClassResult r = runClass(PKG + "OverloadAcrossEnginesFixture", "foo");
        assertEquals(List.of(TestExecution.FAILED), kinds(r), r.failures().toString());
        assertEquals(1, r.failed());
    }

    @Test
    void aGoneNameInAClassWithJunit4AndJupiterTestsIsStoodInForByBoth() {
        TestExecution.ClassResult r = runClass(PKG + "GoneInMixedFixture", "renamedFrom");
        assertEquals(List.of(TestExecution.FAILED), kinds(r), r.failures() + " " + r.notes());
        assertEquals(0, r.passed());
    }

    @Test
    void aGoneNameNextToARequestedFactoryThatFailedFails() {
        TestExecution.ClassResult r = runClass(PKG + "FactoryPartlyFailsFixture", "f", "gone");
        assertEquals(List.of(TestExecution.FAILED, TestExecution.FAILED), kinds(r), r.failures() + " " + r.notes());
        assertEquals(0, r.passed());
    }

    @Test
    void junit4StandInsAreCountedPerTestAcrossEnclosedClasses() {
        TestExecution.ClassResult stopped = runClass(PKG + "EnclosedStoppedFixture", "a", "old");
        assertEquals(List.of(TestExecution.PASSED, TestExecution.ABORTED), kinds(stopped), stopped.notes().toString());
        assertEquals(1, stopped.passed());
        TestExecution.ClassResult mixed = runClass(PKG + "EnclosedMixedFixture", "a", "old");
        assertEquals(List.of(TestExecution.PASSED, TestExecution.CLASS), kinds(mixed), mixed.notes().toString());
    }

    @Test
    void aRunnerThatCannotBeFilteredGivesGoneNamesWhatTheOtherTestsCameTo() {
        TestExecution.ClassResult fails = runClass(PKG + "UnfilterableFailsFixture", "renamedTo", "renamedFrom");
        assertEquals(List.of(TestExecution.FAILED, TestExecution.FAILED), kinds(fails), fails.notes().toString());
        TestExecution.ClassResult nothing = runClass(PKG + "UnfilterableNothingPassesFixture", "renamedFrom");
        assertEquals(List.of(TestExecution.ABORTED), kinds(nothing), nothing.notes().toString());
        assertEquals(0, nothing.passed());
    }

    // ---- What the fifth review found -----------------------------------------------------

    @Test
    void aGoneNameIsNotFailedByAJupiterHalfThatFindsNothing() {
        // Jupiter does not run a private @Test method: the Platform finds nothing in the class
        TestExecution.ClassResult r = runClass(PKG + "HiddenJupiterInJunit4Fixture", "old");
        assertEquals(List.of(TestExecution.CLASS), kinds(r), r.failures().toString());
        assertEquals(0, r.failed(), r.failures().toString());
    }

    @Test
    void aGoneNameIsNotFailedWhenOnlyTheVintageEngineIsThere() throws Exception {
        String vintage = System.getProperty("axiom.test.vintageEngine");
        List<java.net.URL> urls = new ArrayList<>();
        for (String entry : (fixtureClasspath() + File.pathSeparator + vintage).split(File.pathSeparator)) {
            if (!entry.isBlank() && !entry.contains("junit-jupiter-engine")) urls.add(new File(entry).toURI().toURL());
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (java.net.URLClassLoader vintageOnly = new java.net.URLClassLoader(
                urls.toArray(new java.net.URL[0]), ClassLoader.getPlatformClassLoader())) {
            Thread.currentThread().setContextClassLoader(vintageOnly);
            String cls = PKG + "MixedEnginesPassFixture";
            TestExecution.ClassResult r = TestExecution.runClass(vintageOnly, cls, List.of(TestExecution.parse(cls + "#old")));
            assertEquals(List.of(TestExecution.CLASS), kinds(r), r.failures().toString());
            assertEquals(0, r.failed(), r.failures().toString());
            // A requested Jupiter test that nothing can run still fails
            TestExecution.ClassResult modern = TestExecution.runClass(vintageOnly, cls, List.of(TestExecution.parse(cls + "#modern")));
            assertEquals(List.of(TestExecution.FAILED), kinds(modern), modern.failures().toString());
        } finally {
            TestExecution.forget(null);
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void parameterizedRowsWithTheSameNameAreCountedOneByOne() {
        TestExecution.ClassResult r = runClass(PKG + "SameNameRowsFixture", "old");
        assertEquals(List.of(TestExecution.CLASS), kinds(r), r.notes().toString());
        assertEquals(1, r.passed());
    }

    @Test
    void aGoneNameOfAJunit4ClassStoppedInBeforeClassIsAbortedNotFailed() {
        TestExecution.ClassResult r = runClass(PKG + "Junit4BeforeClassAssumeFixture", "old");
        assertEquals(List.of(TestExecution.ABORTED), kinds(r), r.failures().toString());
        assertEquals(0, r.failed());
    }

    // ---- What the sixth review found -----------------------------------------------------

    @Test
    void anOverrideOfAnInheritedJunit4TestKeepsItsOwnOutcomeInAMixedClass() {
        TestExecution.ClassResult foo = runClass(PKG + "OverrideInMixedFixture", "foo");
        assertEquals(List.of(TestExecution.ABORTED), kinds(foo), foo.notes().toString());
        TestExecution.ClassResult bar = runClass(PKG + "OverrideInMixedFixture", "bar");
        assertEquals(List.of(TestExecution.SKIPPED), kinds(bar), bar.notes().toString());
        assertEquals(0, foo.passed() + bar.passed());
    }

    @Test
    void aJunit4RowRequestedByNameIsOnlyThatRowOnTheVintageEngine() throws Exception {
        String vintage = System.getProperty("axiom.test.vintageEngine");
        List<java.net.URL> urls = new ArrayList<>();
        for (String entry : (fixtureClasspath() + File.pathSeparator + vintage).split(File.pathSeparator)) {
            if (!entry.isBlank()) urls.add(new File(entry).toURI().toURL());
        }
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (java.net.URLClassLoader withVintage = new java.net.URLClassLoader(
                urls.toArray(new java.net.URL[0]), ClassLoader.getPlatformClassLoader())) {
            Thread.currentThread().setContextClassLoader(withVintage);
            String cls = PKG + "VintageRowsFixture";
            // The unique id sends the class through the JUnit Platform, where t[1] is found by its method
            String uid = "[engine:junit-vintage]/[runner:" + cls + "]/[test:%5B0%5D]/[test:u%5B0%5D(" + cls + ")]";
            TestExecution.ClassResult r = TestExecution.runClass(withVintage, cls,
                    List.of(TestExecution.parse(cls + "#t[0]"), TestExecution.parse(uid)));
            assertEquals(TestExecution.PASSED, r.outcomes().get(0).kind(), r.failures().toString());
            assertEquals(1, r.outcomes().get(0).invocations(), r.outcomes().toString());
        } finally {
            TestExecution.forget(null);
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    void aDuplicateOfAnIdThatDidNotRunDoesNotSayItRan() {
        Reconciliation rec = new Reconciliation();
        rec.add("gone.T#x");
        rec.add("gone.T#x");
        rec.notRun("gone.T#x", Reconciliation.UNMATCHED, "no classpath");
        String detail = rec.report().lines().get(1).detail();
        assertFalse(detail.contains("ran once"), detail);
        assertTrue(detail.contains(Reconciliation.UNMATCHED), detail);
    }

    @Test
    void aRunWhereNothingMatchesStillWritesTheReportAndAStaleReportIsGone(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp);
        Path report = temp.resolve("r.tsv");
        Files.writeString(report, "stale\n");
        Path tests = Files.writeString(temp.resolve("ids.txt"), "com.gone.A#t\nno id\n");
        String[] args = {"run", "--manifest", manifest.toString(), "--tests", "@" + tests, "--in-process",
                "--threads", "1", "--reconcile-out", report.toString()};
        try {
            capture(args);
        } catch (AxiomRunner.NothingMatchedException expected) {
            // the run fails; the report is written first
        }
        List<String> rows = Files.readAllLines(report);
        assertEquals(List.of(Reconciliation.HEADER), rows.subList(0, 1));
        assertEquals(3, rows.size(), rows.toString());
        assertTrue(rows.get(1).startsWith("com.gone.A#t\tunmatched"), rows.toString());
        assertTrue(rows.get(2).startsWith("no id\tinvalid"), rows.toString());

        // A refused run (missing manifest) leaves no report of an earlier run behind
        Files.writeString(report, "stale\n");
        try {
            capture(new String[] {"run", "--manifest", temp.resolve("missing.tsv").toString(), "--tests", "a.B#c",
                    "--reconcile-out", report.toString(), "--build-status", temp.resolve("no-stamp").toString()});
        } catch (RuntimeException expected) {
            // whatever the refusal, the old report is gone
        }
        assertFalse(Files.exists(report));
    }

    // ---- The account of a whole request ----------------------------------------------------

    @Test
    void everyLineOfTheRequestHasExactlyOneOutcome() {
        Reconciliation rec = new Reconciliation();
        assertTrue(rec.add("a.T#x"));
        assertTrue(rec.add("a.T#y"));
        assertFalse(rec.add("a.T#x"), "a duplicate does not run again");
        assertTrue(rec.add("nonsense"));
        assertTrue(rec.add("gone.T#z"));
        assertTrue(rec.add("b.T#flavored"));
        assertTrue(rec.add("c.T#heavy"));
        rec.notRun("nonsense", Reconciliation.INVALID, "neither");
        rec.notRun("gone.T#z", Reconciliation.UNMATCHED, "no classpath");
        rec.dispatched("a.T#x", ":app");
        rec.dispatched("a.T#y", ":app");
        rec.dispatched("b.T#flavored", ":app");
        rec.dispatched("b.T#flavored", ":app:testPaid");
        rec.markUndispatched(Reconciliation.OTHER_LANE, "the heavy lane runs it");
        rec.reported("a.T#x", TestExecution.PASSED, 3, null);
        rec.reported("b.T#flavored", TestExecution.PASSED, 1, null);
        rec.reported("b.T#flavored", TestExecution.FAILED, 1, "boom");
        // a.T#y never reports

        Reconciliation.Report r = rec.report();
        assertEquals(7, r.requested());
        assertEquals(List.of(TestExecution.PASSED, Reconciliation.UNACCOUNTED, Reconciliation.DUPLICATE,
                        Reconciliation.INVALID, Reconciliation.UNMATCHED, TestExecution.FAILED, Reconciliation.OTHER_LANE),
                r.lines().stream().map(Reconciliation.Line::outcome).toList());
        assertEquals(7, r.counts().values().stream().mapToInt(Integer::intValue).sum(), "the counts add up to the request");
        assertEquals(2, r.lines().get(5).tasks());
        assertTrue(r.lines().get(5).detail().contains("boom"), r.lines().get(5).detail());
        assertEquals(List.of("a.T#y", "nonsense", "gone.T#z"),
                r.notAccountedFor().stream().map(Reconciliation.Line::id).toList());
        String line = r.describe();
        assertTrue(line.startsWith("7 requested ids: 1 passed, 1 failed, 1 duplicate, 1 in the other lane,"), line);
        assertTrue(line.contains("1 unaccounted"), line);
        assertTrue(line.contains("1 ran in several test tasks"), line);
        assertTrue(line.contains("1 stand for more than one test execution"), line);
    }

    @Test
    void theReportKeepsIdsWithTabsAndNewlinesOnOneRow() {
        Reconciliation rec = new Reconciliation();
        rec.add("a.T#name with\ta tab \\ and\nmore");
        rec.notRun("a.T#name with\ta tab \\ and\nmore", Reconciliation.UNMATCHED, "x\ty");
        List<String> tsv = rec.report().tsv();
        assertEquals(Reconciliation.HEADER, tsv.get(0));
        assertEquals("a.T#name with\\ta tab \\\\ and\\nmore\tunmatched\t0\t0\tx\\ty", tsv.get(1));
    }

    @Test
    void aWorkerReplyCarriesTheOutcomeOfEveryRequestedTest() {
        List<TestExecution.Requested> specs = List.of(
                TestExecution.parse("a.T#x"), TestExecution.parse("a.T#name\twith a tab"));
        String column = AxiomWorkerMain.outcomeLines(specs, List.of(
                new TestExecution.Outcome(TestExecution.SKIPPED, 0), new TestExecution.Outcome(TestExecution.PASSED, 4)));
        String reply = "a.T\t1\t0\t\t\twallMs=1\t" + AxiomWorkerMain.b64(column) + "\t1";
        ForkedRun.ClassOutcome o = ForkedRun.parseReply(AxiomWorkerMain.b64(reply)).get(0);
        assertEquals(1, o.skipped());
        assertEquals(new TestExecution.Outcome(TestExecution.SKIPPED, 0), o.outcomes().get("a.T#x"));
        assertEquals(new TestExecution.Outcome(TestExecution.PASSED, 4), o.outcomes().get("a.T#name\twith a tab"));
        // A reply without the column (an older worker) has none
        assertNull(ForkedRun.parseReply(AxiomWorkerMain.b64("a.T\t1\t0")).get(0).outcomes());
    }

    // ---- End to end ------------------------------------------------------------------------

    @Test
    void aRunAccountsForEveryRequestedIdInProcessAndForked(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp);
        List<String> ids = List.of(
                JUPITER + "#passes", JUPITER + "#disabled", JUPITER + "#aborts", JUPITER + "#parameterized",
                JUPITER + "#factory", JUPITER + "#passes", PARTLY + "#first", PARTLY + "#wasATest",
                JUNIT4 + "#passes", JUNIT4 + "#ignored", "not an id", "com.gone.NoSuchTest#t");
        for (String mode : List.of("axiom.runner.inprocess", "axiom.runner.forked")) {
            Properties saved = (Properties) System.getProperties().clone();
            System.setProperty(mode, "true");
            AxiomRunner.RunSummary s;
            try {
                s = AxiomRunner.run(manifest, ids, null, 2);
            } finally {
                System.setProperties(saved);
            }
            Reconciliation.Report r = s.reconciliation();
            assertNotNull(r, mode);
            assertEquals(ids.size(), r.requested(), mode);
            assertEquals(List.of(TestExecution.PASSED, TestExecution.SKIPPED, TestExecution.ABORTED, TestExecution.PASSED,
                            TestExecution.PASSED, Reconciliation.DUPLICATE, TestExecution.PASSED,
                            Reconciliation.COVERED_BY_CLASS, TestExecution.PASSED, TestExecution.SKIPPED,
                            Reconciliation.INVALID, Reconciliation.UNMATCHED),
                    r.lines().stream().map(Reconciliation.Line::outcome).toList(), mode + ": " + s.failures());
            assertEquals(3, r.lines().get(3).invocations(), mode);
            assertEquals(0, s.failed(), mode + ": " + s.failures());
            assertEquals(6, s.passed(), mode);
            assertEquals(3, s.skipped(), mode);
            // 12 lines = 6 passed + 3 skipped + 1 duplicate + 2 that are not on any classpath
            assertEquals(s.passed() + s.skipped() + 1 + 2, r.requested(), mode);
            assertEquals(0, r.count(Reconciliation.UNACCOUNTED), mode);
        }
    }

    @Test
    void theCliWritesTheReportAndStrictModeFailsOnAnIdThatDidNotRun(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp);
        Path tests = Files.writeString(temp.resolve("selected.txt"),
                JUPITER + "#passes\n" + JUPITER + "#passes\n" + JUNIT4 + "#ignored\ncom.gone.NoSuchTest#t\n");
        Path report = temp.resolve("out/reconcile.tsv");

        String[] lenient = {"run", "--manifest", manifest.toString(), "--tests", "@" + tests, "--in-process",
                "--threads", "1", "--allow-unmatched", "--reconcile-out", report.toString()};
        Captured ok = capture(lenient);
        assertEquals(0, ok.exit(), ok.err());
        assertTrue(ok.out().contains("1 tests executed (1 passed, 0 failed), 1 skipped"), ok.out());
        assertTrue(ok.out().contains("4 requested ids: 1 passed, 1 skipped, 1 duplicate, 1 on no module classpath; 0 unaccounted"),
                ok.out());
        List<String> rows = Files.readAllLines(report);
        assertEquals(5, rows.size(), "a header and one row per line of --tests: " + rows);
        assertTrue(rows.get(4).startsWith("com.gone.NoSuchTest#t\tunmatched\t0\t0\t"), rows.get(4));

        String[] strict = new String[lenient.length + 1];
        System.arraycopy(lenient, 0, strict, 0, lenient.length);
        strict[lenient.length] = "--strict-reconcile";
        Captured refused = capture(strict);
        assertEquals(1, refused.exit());
        assertTrue(refused.err().contains("--strict-reconcile: 1 of 4 requested id(s) have no outcome"), refused.err());
        assertTrue(refused.err().contains("com.gone.NoSuchTest#t (unmatched"), refused.err());
    }

    @Test
    void theMetricsFileCountsTheIdsPerOutcome(@TempDir Path temp) throws Exception {
        Path manifest = manifest(temp);
        Path metrics = temp.resolve("metrics.txt");
        Captured c = capture(new String[] {"run", "--manifest", manifest.toString(), "--tests",
                JUPITER + "#passes," + JUPITER + "#parameterized," + JUNIT4 + "#assumes", "--in-process", "--threads", "1",
                "--metrics-out", metrics.toString()});
        assertEquals(0, c.exit(), c.err());
        List<String> lines = Files.readAllLines(metrics);
        assertTrue(lines.contains("skipped=1"), lines.toString());
        assertTrue(lines.contains("ids.passed=2"), lines.toString());
        assertTrue(lines.contains("ids.aborted=1"), lines.toString());
        assertTrue(lines.contains("invocations=5"), "1 + 3 + 1: " + lines);
    }

    // ---- Helpers ---------------------------------------------------------------------------

    private static ClassLoader loader() {
        return ReconciliationTest.class.getClassLoader();
    }

    /** A loader that hides the JUnit Platform launcher and JUnit 4, so Jupiter classes take the direct path. */
    private static ClassLoader noLauncher() {
        return new ClassLoader(loader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("org.junit.platform.launcher.") || name.startsWith("org.junit.runner.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };
    }

    private static TestExecution.ClassResult runClass(String className, String... methods) {
        List<TestExecution.Requested> specs = new ArrayList<>();
        for (String m : methods) specs.add(TestExecution.parse(className + "#" + m));
        return TestExecution.runClass(loader(), className, specs);
    }

    private static List<String> kinds(TestExecution.ClassResult r) {
        return r.outcomes().stream().map(TestExecution.Outcome::kind).toList();
    }

    private static Path manifest(Path temp) throws Exception {
        Path manifest = temp.resolve("classpaths.tsv");
        Files.writeString(manifest, ":fixture\ttest\t" + temp + "\t" + fixtureClasspath() + "\t\t\n", StandardCharsets.UTF_8);
        return manifest;
    }

    /** This JVM's test classpath (JUnit, the fixtures), minus Axiom's own classes. */
    private static String fixtureClasspath() {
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

    private record Captured(int exit, String out, String err) {}

    /** Runs the CLI; `axiom run` sets system properties (worker sizes, budget), so they are all put back. */
    private static Captured capture(String[] args) throws Exception {
        Properties saved = (Properties) System.getProperties().clone();
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        System.setOut(new PrintStream(o, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(e, true, StandardCharsets.UTF_8));
        int exit;
        try {
            exit = AxiomMain.runCli(args);
        } finally {
            System.setOut(out);
            System.setErr(err);
            System.setProperties(saved);
        }
        return new Captured(exit, o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8));
    }
}
