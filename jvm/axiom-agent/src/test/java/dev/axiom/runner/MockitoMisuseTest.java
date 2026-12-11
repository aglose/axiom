package dev.axiom.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A failure that is Mockito's report of a misuse names the test that made the misuse, which is
 * usually not the test that failed: Mockito reports it at the next Mockito call on the thread.
 */
class MockitoMisuseTest {

    private static final String FIXTURE = "dev.axiom.fixtures.MockitoMisuseFixture";

    // What a worker sends back for a JUnit 4 test: the Failure text, newlines flattened
    private static final String VERIFY_ELSEWHERE = "com.x.PrivacyQuizHandlerTest#should not show quiz"
            + " -> [failed alone] should not show quiz(com.x.PrivacyQuizHandlerTest): Missing method call for verify(mock) here:"
            + " -> at com.x.PrivacyQuizHandlerTest$should hide quiz$1.invokeSuspend(PrivacyQuizHandlerTest.kt:125)"
            + "  Example of correct verification:     verify(mock).doSomething()";
    private static final String MATCHER_HERE = "com.x.MetricsStateTest#AppWorkout should map Connected"
            + " -> [failed in a shared JVM and again alone] AppWorkout should map Connected(com.x.MetricsStateTest):"
            + " Misplaced or misused argument matcher detected here:  -> at com.x.MetricsStateTest.AppWorkout should map"
            + " Connected(MetricsStateTest.kt:66)  You cannot use argument matchers outside of verification or stubbing.";
    private static final List<String> QUIZ_TESTS = List.of(
            "com.x.PrivacyQuizHandlerTest#should not show quiz", "com.x.PrivacyQuizHandlerTest#should hide quiz",
            "com.x.PrivacyQuizHandlerTest#shows quiz", "com.x.MetricsStateTest#AppWorkout should map Connected");

    private static MockitoMisuse.Misuse diagnose(String failure, String... runTests) {
        return MockitoMisuse.diagnose(failure, MockitoMisuse.runTestSet(List.of(runTests)));
    }

    /** A JUnit 4 failure of {@code cls#name}: the text starts with name(cls). */
    private static String junit4(String id, String frame) {
        int hash = id.indexOf('#');
        return id + " -> [failed alone] " + id.substring(hash + 1) + "(" + id.substring(0, hash) + "):"
                + "  Missing method call for verify(mock) here: -> at " + frame + "  Example of correct verification:";
    }

    /** A JUnit Platform failure: the id carries the display name, the text starts with the exception. */
    private static String platform(String id, String frame) {
        return id + " -> [failed alone] org.mockito.exceptions.misusing.UnfinishedVerificationException:"
                + "  Missing method call for verify(mock) here: -> at " + frame + "  Example of correct verification:";
    }

    private static MockitoMisuse.Blame blame(String failure, String... runTests) {
        return diagnose(failure, runTests).blame();
    }

    @Test
    void aVerifyWithoutACallInAnotherTestOfTheRunIsBlamedOnThatTest() {
        MockitoMisuse.Misuse m = MockitoMisuse.diagnose(VERIFY_ELSEWHERE, MockitoMisuse.runTestSet(QUIZ_TESTS));
        assertNotNull(m);
        assertEquals("com.x.PrivacyQuizHandlerTest", m.testClass(), "a Kotlin lambda belongs to its outer class");
        assertEquals("should hide quiz", m.testMethod());
        assertEquals("PrivacyQuizHandlerTest.kt:125", m.source());
        assertEquals(MockitoMisuse.Blame.EARLIER_TEST, m.blame());
        String line = MockitoMisuse.label(VERIFY_ELSEWHERE, m);
        assertTrue(line.startsWith("com.x.PrivacyQuizHandlerTest#should not show quiz -> [failed alone] ["
                + MockitoMisuse.TAG + "] the misuse (verify(mock) without a method call) is in test"
                + " com.x.PrivacyQuizHandlerTest#should hide quiz at PrivacyQuizHandlerTest.kt:125, which ran before"
                + " this one in the same JVM (or this test called it);"), line);
        assertTrue(line.endsWith(VERIFY_ELSEWHERE.substring(VERIFY_ELSEWHERE.indexOf("should not show quiz(com"))), line);

        // Without the run's tests nothing proves the frame is a test: only the location is given
        MockitoMisuse.Misuse unknown = MockitoMisuse.diagnose(VERIFY_ELSEWHERE);
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, unknown.blame());
        assertTrue(MockitoMisuse.label(VERIFY_ELSEWHERE, unknown).contains("is at com.x.PrivacyQuizHandlerTest$should hide quiz$1"
                + ".invokeSuspend(PrivacyQuizHandlerTest.kt:125): in this test, its setup or a helper, or in a test that ran"
                + " before it"), MockitoMisuse.label(VERIFY_ELSEWHERE, unknown));
    }

    @Test
    void aMatcherMisusedInTheFailingTestItselfSaysSo() {
        MockitoMisuse.Misuse m = MockitoMisuse.diagnose(MATCHER_HERE);
        assertNotNull(m);
        assertEquals("AppWorkout should map Connected", m.testMethod(), "a Kotlin name with spaces");
        assertTrue(m.inThisTest());
        assertTrue(MockitoMisuse.label(MATCHER_HERE, m).contains(
                "-> [failed in a shared JVM and again alone] [" + MockitoMisuse.TAG + "] this test misuses Mockito at"
                        + " MetricsStateTest.kt:66 (an argument matcher outside a stubbing or verification). "),
                MockitoMisuse.label(MATCHER_HERE, m));
    }

    @Test
    void jUnitPlatformFailuresGetTheLocationOnly() {
        // Display names, @Nested tests under their outer class, and even plain method() ids prove nothing
        String[] ids = {"com.FooTest#adds()", "com.FooTest#[1] 1, 2", "com.FooTest#repetition 1 of 3", "com.FooTest#adds two numbers",
            "com.RepoTest#save(null) throws", "com.FooTest#saves", "com.FooTest#returnsNull()"};
        for (String id : ids) {
            assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(platform(id, "com.FooTest.adds(FooTest.java:14)"),
                    "com.FooTest#adds", "com.FooTest#saves", "com.FooTest#returnsNull", "com.RepoTest#save"), id);
        }
        String line = platform("com.FooTest#adds()", "com.FooTest.adds(FooTest.java:14)");
        assertTrue(MockitoMisuse.label(line, MockitoMisuse.diagnose(line)).startsWith("com.FooTest#adds() -> [failed alone] ["
                + MockitoMisuse.TAG + "] the misuse (verify(mock) without a method call) is at com.FooTest.adds(FooTest.java:14): "));
    }

    @Test
    void setupHelpersAndInheritedTestsAreNeverBlamedOnAnotherTest() {
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY,
                blame(junit4("com.FooTest#b", "com.FooTest.setUp(FooTest.java:9)"), "com.FooTest#a", "com.FooTest#b"));
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY,
                blame(junit4("com.FooTest#b", "com.support.MockHelpersKt.stubAll(MockHelpers.kt:5)"), "com.FooTest#b"));
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY,
                blame(junit4("com.SubTest#adds", "com.BaseTest.adds(BaseTest.java:9)"), "com.SubTest#adds", "com.BaseTest#adds"));
    }

    @Test
    void junit4NamesResolveExactly() {
        assertEquals(MockitoMisuse.Blame.THIS_TEST, blame(junit4("com.FooTest#adds[2]", "com.FooTest.adds(FooTest.java:14)")));
        assertEquals(MockitoMisuse.Blame.THIS_TEST, blame(junit4("com.FooTest#adds(1, 2) [0]", "com.FooTest.adds(FooTest.java:14)"),
                "com.FooTest#adds"));
        // A Kotlin name with parentheses is not the test named by its prefix, nor told apart from it
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("com.FooTest#adds (fast)", "com.FooTest.adds(FooTest.kt:14)"),
                "com.FooTest#adds", "com.FooTest#adds (fast)"));
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("com.FooTest#adds (fast)", "com.FooTest.adds(FooTest.kt:14)")));
        MockitoMisuse.Misuse parens = diagnose(junit4("com.FooTest#returns value (cached)", "com.FooTest.returns value (cached)(FooTest.kt:14)"));
        assertEquals("FooTest.kt:14", parens.source());
        assertTrue(parens.inThisTest());
        // A '$' in a Java method name is part of the name
        assertEquals(MockitoMisuse.Blame.EARLIER_TEST, blame(junit4("com.FooTest#adds", "com.FooTest.adds$edge(FooTest.java:9)"),
                "com.FooTest#adds", "com.FooTest#adds$edge"));
        // An id whose text does not start with its own name(Class) proves nothing
        String mismatch = junit4("com.FooTest#adds", "com.FooTest.adds(FooTest.java:14)").replace("adds(com.FooTest)", "other(com.FooTest)");
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(mismatch));
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("A#", "A$$1.invoke(A.kt:3)")), "an empty name");
    }

    @Test
    void variantsOfTheFailingTestsOwnMethodAreThisTest() {
        // Robolectric runs one method per SDK: adds[28] and adds (the last SDK has no marker)
        assertEquals(MockitoMisuse.Blame.THIS_TEST, blame(junit4("p.FooTest#adds[28]", "p.FooTest.adds(FooTest.kt:14)"),
                "p.FooTest#adds[28]", "p.FooTest#adds"));
        assertEquals(MockitoMisuse.Blame.THIS_TEST, blame(junit4("X#adds[1]", "X.adds(X.kt:3)"), "X#adds", "X#adds[1]"));
        assertEquals(MockitoMisuse.Blame.THIS_TEST, blame(junit4("X#adds(1, 2) [0]", "X.adds(X.kt:3)"), "X#adds", "X#adds(1, 2) [0]"));
        // A name with " -> " in it cuts the id at that arrow: then nothing is named
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("X#adds[0: 1 -> 2]", "X.adds(X.java:3)"), "X#adds[0: 1 -> 2]"));
        // A base class's test and a helper's synthetic body are never named
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("com.SubTest#b", "com.BaseTest.a(BaseTest.java:9)"),
                "com.SubTest#b", "com.BaseTest#a", "com.SubTest#a"));
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(junit4("com.FooTest#b", "com.FooTest.a$default(FooTest.kt:9)"),
                "com.FooTest#b", "com.FooTest#a"));
        // A source without an extension
        assertEquals("SourceFile:12", diagnose(junit4("com.FooTest#b", "com.FooTest.b(SourceFile:12)")).source());
    }

    @Test
    void lambdasAndAnonymousClassesBelongToTheTestTheyAreWrittenIn() {
        assertTrue(diagnose(junit4("com.FooTest#b", "com.FooTest.b$lambda$0(FooTest.kt:14)")).inThisTest());
        assertTrue(diagnose(junit4("com.FooTest#b", "com.FooTest.b$lambda$3$lambda$2$lambda$1(FooTest.kt:14)")).inThisTest());
        MockitoMisuse.Misuse java = diagnose(junit4("a.FooTest#other", "a.FooTest.lambda$stubsHalf$0(FooTest.java:9)"),
                "a.FooTest#other", "a.FooTest#stubsHalf");
        assertEquals("stubsHalf", java.testMethod());
        assertEquals(MockitoMisuse.Blame.EARLIER_TEST, java.blame());
        MockitoMisuse.Misuse anonymous = diagnose(junit4("a.FooTest#other", "a.FooTest$1.run(FooTest.java:9)"), "a.FooTest#other");
        assertNull(anonymous.testMethod());
        assertEquals("a.FooTest", anonymous.testClass());
        MockitoMisuse.Misuse nestedLambda = diagnose(junit4("com.Outer$Inner#b", "com.Outer$Inner$b$1.invokeSuspend(Outer.kt:14)"));
        assertEquals("com.Outer$Inner", nestedLambda.testClass());
        assertTrue(nestedLambda.inThisTest());
        MockitoMisuse.Misuse otherInNested = diagnose(junit4("a.FooTest$WhenEmpty#x", "a.FooTest$WhenEmpty$test a$1.invoke(FooTest.kt:12)"),
                "a.FooTest$WhenEmpty#x", "a.FooTest$WhenEmpty#test a");
        assertEquals("test a", otherInNested.testMethod());
        assertEquals(MockitoMisuse.Blame.EARLIER_TEST, otherInNested.blame());
        // An anonymous class in a nested class, seen from the outer class: no method, even if one is called Inner
        MockitoMisuse.Misuse anonymousInNested = diagnose(junit4("com.Outer#b", "com.Outer$Inner$1.answer(Outer.java:14)"),
                "com.Outer#b", "com.Outer#Inner");
        assertEquals("com.Outer$Inner", anonymousInNested.testClass());
        assertNull(anonymousInNested.testMethod());
    }

    @Test
    void displayNamesWithArrowsAndOddBracketsStayInOnePiece() {
        // ForkedRun puts the path tag after the first arrow; the label follows it
        String arrow = "com.FooTest#[1] a -> [failed alone] b -> org.mockito.exceptions.misusing.UnfinishedVerificationException:"
                + "  Missing method call for verify(mock) here: -> at com.FooTest.adds(FooTest.java:14)";
        MockitoMisuse.Misuse m = diagnose(arrow, "com.FooTest#adds", "com.FooTest#a");
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, m.blame());
        assertTrue(MockitoMisuse.label(arrow, m).startsWith("com.FooTest#[1] a -> [failed alone] [" + MockitoMisuse.TAG + "] "));
        String saved = "com.RepoTest#save -> returns id -> org.mockito.exceptions.misusing.InvalidUseOfMatchersException:"
                + "  Misplaced or misused argument matcher detected here:  -> at com.RepoTest.savesId(RepoTest.kt:30) ";
        assertEquals(MockitoMisuse.Blame.LOCATION_ONLY, blame(saved, "com.RepoTest#save", "com.RepoTest#savesId"));
        String odd = "com.FooTest#x -> [y] Missing method call for verify(mock) here: -> at com.FooTest.x(FooTest.java:3)";
        assertTrue(MockitoMisuse.label(odd, MockitoMisuse.diagnose(odd)).startsWith("com.FooTest#x -> [" + MockitoMisuse.TAG + "] "));
    }

    @Test
    void aHugeLineWithManyLocationsIsQuick() {
        String line = "a.FooTest#x -> Missing method call for verify(mock) here: " + "-> at (".repeat(30_000);
        long t0 = System.nanoTime();
        assertNull(MockitoMisuse.diagnose(line));
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "took " + (System.nanoTime() - t0) / 1_000_000L + " ms");
    }

    @Test
    void otherFailuresAreLeftAlone() {
        assertNull(MockitoMisuse.diagnose("a.FooTest#x -> [failed alone] java.lang.AssertionError: expected:<1> but was:<2>"));
        assertNull(MockitoMisuse.diagnose("a.FooTest#x -> Wanted but not invoked: callback.run(); -> at a.FooTest.x(FooTest.java:3)"),
                "a real verification failure is reported where it happens");
        assertNull(MockitoMisuse.diagnose("Missing method call for verify(mock) here: -> at a.B.c(B.java:1)"), "no id");
        assertNull(MockitoMisuse.diagnose("a.FooTest#x -> Missing method call for verify(mock) here:"), "no location");
        AxiomRunner.RunSummary plain = new AxiomRunner.RunSummary(2, 1, 1, 0L, 0L, 0L,
                List.of("a.FooTest#x -> boom"), List.of("a note"));
        assertSame(plain, MockitoMisuse.annotate(plain, List.of("a.FooTest#x")));
    }

    @Test
    void theNoteListsEachMisuseOnceAndCountsAreUnchanged() {
        AxiomRunner.RunSummary s = new AxiomRunner.RunSummary(10, 7, 3, 1L, 2L, 3L,
                List.of(VERIFY_ELSEWHERE, VERIFY_ELSEWHERE.replace("should not show quiz", "shows quiz"), MATCHER_HERE),
                List.of("first"));
        AxiomRunner.RunSummary a = MockitoMisuse.annotate(s, QUIZ_TESTS);
        assertEquals(List.of(10, 7, 3), List.of(a.totalRequested(), a.passed(), a.failed()));
        assertEquals(3, a.failures().size());
        assertTrue(a.failures().stream().allMatch(f -> f.contains("[" + MockitoMisuse.TAG + "]")), a.failures().toString());
        assertEquals("first", a.notes().get(0));
        String note = a.notes().get(1);
        assertTrue(note.startsWith(MockitoMisuse.NOTE_PREFIX + "3 failure(s) are Mockito's report of a misuse ["
                + MockitoMisuse.TAG + "], 2 of them made in another test. Fix the misuse at:"
                + " com.x.PrivacyQuizHandlerTest#should hide quiz (PrivacyQuizHandlerTest.kt:125),"
                + " com.x.MetricsStateTest#AppWorkout should map Connected (MetricsStateTest.kt:66). "), note);
    }

    /** End to end, with real Mockito on a forked worker: the innocent tests fail, and the label says who misused it. */
    @Test
    void aRealRunBlamesTheTestsThatMisusedMockito(@TempDir Path temp) throws Exception {
        Path manifest = V034RunnerRegressionTest.manifest(temp, Map.of(), null);
        List<String> ids = List.of(FIXTURE + "#a_passes", FIXTURE + "#b_verifyNamesNoCall", FIXTURE + "#c_innocent",
                FIXTURE + "#d_matcherInAssertion", FIXTURE + "#e_innocent");
        AxiomRunner.RunSummary s = V034RunnerRegressionTest.forked(() -> AxiomRunner.run(manifest, ids, null, 1)).summary();
        assertEquals(2, s.failed(), s.failures().toString());
        assertEquals(3, s.passed());
        String c = s.failures().stream().filter(f -> f.startsWith(FIXTURE + "#c_innocent -> ")).findFirst().orElseThrow();
        assertTrue(c.contains("[" + MockitoMisuse.TAG + "] the misuse (verify(mock) without a method call) is in test "
                + FIXTURE + "#b_verifyNamesNoCall at MockitoMisuseFixture.java:"), c);
        String e = s.failures().stream().filter(f -> f.startsWith(FIXTURE + "#e_innocent -> ")).findFirst().orElseThrow();
        assertTrue(e.contains("is in test " + FIXTURE + "#d_matcherInAssertion at MockitoMisuseFixture.java:"), e);
        assertTrue(s.notes().stream().anyMatch(n -> n.startsWith(MockitoMisuse.NOTE_PREFIX + "2 failure(s)")
                && n.contains("2 of them made in another test")), s.notes().toString());

        // Run alone, the innocent test passes: the failure was never its own
        AxiomRunner.RunSummary alone = V034RunnerRegressionTest.forked(
                () -> AxiomRunner.run(manifest, List.of(FIXTURE + "#c_innocent"), null, 1)).summary();
        assertEquals(0, alone.failed(), alone.failures().toString());
    }
}
