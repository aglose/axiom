package dev.axiom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.agent.AxiomClassTransformer;
import dev.axiom.boot.AxiomProbes;
import dev.axiom.cli.AxiomMain;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * A test depends on the code that computed the values it reads, also when that code ran once,
 * earlier, in the same JVM: in another test, or outside any test.
 *
 * <p>Found by an adopter's fault-injection study (12 December 2026): doubling the return value
 * of {@code RateFormula.rate} failed five tests that were not selected. They read
 * {@code RateTable} values, which a static initializer had built through a reference to
 * {@code rate} before those tests ran; their witnesses named the table class but not
 * {@code rate}.
 *
 * <p>The fixture classes ({@code com.demo.cached}) are instrumented by the real transformer and
 * loaded by a fresh class loader per test, so each test starts with nothing initialized. Tests
 * are driven through {@link AxiomProbes#beginTest} / {@link AxiomProbes#endTest}, as the JUnit
 * hooks do; code that JUnit runs outside those (constructing the test instance,
 * {@code @BeforeAll}) is simply run between them.
 */
class CachedStateWitnessTest {

    private static final String PKG = "com.demo.cached.";
    private static final String RATE = "M:com/demo/cached/RateFormula#rate(I)D";
    private static final String REST_SECONDS = "M:com/demo/cached/RateFormula#restSeconds(I)D";
    private static final String PRICE_RATE = "M:com/demo/cached/PriceRule#rate()I";
    private static final List<String> FIXTURES = List.of(
            "RateFormula", "RateTable", "LazyTable", "LazyHolder", "Memo", "Scale",
            "RecoveringInit", "SlowInit", "SlowInit$Gate", "Unrelated",
            "PriceRule", "PriceList", "PriceIndex", "PriceFloor", "PriceReaders", "RateCache",
            "SharedRate", "SharedRateReader", "Registry", "RegistryInstaller", "SlowLazy", "SlowLazy$Gate");

    @TempDir
    Path temp;

    private Path witnessFile;
    private ClassLoader loader;

    @BeforeEach
    void freshJvmState() {
        AxiomProbes.reset();
        witnessFile = temp.resolve("witness.jsonl");
        AxiomProbes.configureOutput(witnessFile);
        loader = new InstrumentingLoader();
    }

    @AfterEach
    void leaveNothingOpen() {
        AxiomProbes.setCumulative(false);
        AxiomProbes.reset();
        System.clearProperty("demo.cached.rate");
    }

    // ---- The reported miss, in both orders ---------------------------------------------------

    @Test
    void tableReadersAreSelectedWhenTheFormulaTestsRanFirst() throws Exception {
        test("FormulaTest#rateAtTen", () -> call("RateFormula", "rate", 10));
        test("TableTest#lastValue", () -> call("RateTable", "lastValue"));
        test("TableTest#firstValue", () -> call("RateTable", "firstValue"));
        test("UnrelatedTest#rest", () -> call("Unrelated", "rest"));

        assertEquals(
                Set.of("FormulaTest#rateAtTen", "TableTest#lastValue", "TableTest#firstValue"),
                selectedAfterChangingRate());
    }

    @Test
    void tableReadersAreSelectedWhenTheTableTestsRanFirst() throws Exception {
        test("UnrelatedTest#rest", () -> call("Unrelated", "rest"));
        test("TableTest#firstValue", () -> call("RateTable", "firstValue"));
        test("TableTest#lastValue", () -> call("RateTable", "lastValue"));
        test("FormulaTest#rateAtTen", () -> call("RateFormula", "rate", 10));

        assertEquals(
                Set.of("FormulaTest#rateAtTen", "TableTest#lastValue", "TableTest#firstValue"),
                selectedAfterChangingRate());
    }

    @Test
    void aClassInitializedOutsideAnyTestStillGivesItsReadersWhatItsInitializerRan() throws Exception {
        // No witness of the adopter's table tests named rate: the table was built before
        // the first of them started (a field initializer of the test class does that)
        test("FormulaTest#rateAtTen", () -> call("RateFormula", "rate", 10));
        call("RateTable", "lastValue");
        test("TableTest#lastValue", () -> call("RateTable", "lastValue"));
        test("TableTest#firstValue", () -> call("RateTable", "firstValue"));
        // Much later, in another class, with nothing of the table's fixture left
        test("OtherTest#rest", () -> call("Unrelated", "rest"));
        test("OtherTest#alsoReadsTheTable", () -> call("RateTable", "firstValue"));

        Map<String, Witness> w = witnesses();
        for (String reader : List.of("TableTest#lastValue", "TableTest#firstValue", "OtherTest#alsoReadsTheTable")) {
            assertTrue(w.get(reader).atoms.contains(RATE), reader + " reads values that rate computed");
        }
        assertFalse(w.get("OtherTest#rest").atoms.contains(RATE));
        assertEquals(
                Set.of("FormulaTest#rateAtTen", "TableTest#lastValue", "TableTest#firstValue",
                        "OtherTest#alsoReadsTheTable"),
                selectedAfterChangingRate());
    }

    // ---- A static final read as a field, set by an initializer that calls a helper -------------

    @Test
    void aFieldReaderIsSelectedWhenAnEarlierTestOfItsClassInitializedTheValue() throws Exception {
        // The first test initializes the class and asserts nothing; the second one only reads
        // the field, and is the only test that fails when the helper changes
        test("PriceTest#aWarm", () -> call("PriceReaders", "total"));
        test("PriceTest#bReader", () -> call("PriceReaders", "total"));
        test("FloorTest#reads", () -> call("PriceReaders", "floor"));

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("PriceTest#bReader").atoms.contains(PRICE_RATE), w.get("PriceTest#bReader").atoms.toString());
        assertTrue(w.get("PriceTest#bReader").atoms.contains("M:com/demo/cached/PriceList#<clinit>()V"));
        assertTrue(w.get("PriceTest#bReader").sealed);
        assertEquals(Set.of("PriceTest#aWarm", "PriceTest#bReader"), selectedAfterRaisingThePrice());
    }

    @Test
    void fieldReadersInOtherClassesAreSelectedWhicheverOfThemInitializedTheValue() throws Exception {
        test("FloorTest#reads", () -> call("PriceReaders", "floor"));
        test("ReaderTest#reads", () -> call("PriceReaders", "total"));
        test("OtherReaderTest#reads", () -> call("PriceReaders", "total"));
        test("WarmTest#warm", () -> call("PriceReaders", "total"));

        assertFalse(witnesses().get("FloorTest#reads").atoms.contains(PRICE_RATE), "the control never ran rate");
        assertEquals(
                Set.of("ReaderTest#reads", "OtherReaderTest#reads", "WarmTest#warm"),
                selectedAfterRaisingThePrice());
    }

    @Test
    void aReaderDependsOnWhatTheInitializersBehindItsValueRan() throws Exception {
        // The index is computed from the list, the list from rate: the reader of the index is
        // two initializers away from the method that changes
        test("IndexTest#first", () -> call("PriceReaders", "doubled"));
        test("IndexTest#second", () -> call("PriceReaders", "doubled"));
        test("ListTest#reads", () -> call("PriceReaders", "total"));
        test("FloorTest#reads", () -> call("PriceReaders", "floor"));

        assertEquals(
                Set.of("IndexTest#first", "IndexTest#second", "ListTest#reads"),
                selectedAfterRaisingThePrice());
    }

    @Test
    void aReaderDependsOnInitializersThatRanInDifferentTests() throws Exception {
        // Reversed: the list is initialized by one test, the index (which only reads the list's
        // field) by a later one, and a third test reads nothing but the index
        test("ListTest#reads", () -> call("PriceReaders", "total"));
        test("IndexTest#first", () -> call("PriceReaders", "doubled"));
        test("IndexTest#second", () -> call("PriceReaders", "doubled"));
        test("FloorTest#reads", () -> call("PriceReaders", "floor"));

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("IndexTest#second").atoms.contains(PRICE_RATE), w.get("IndexTest#second").atoms.toString());
        assertEquals(
                Set.of("ListTest#reads", "IndexTest#first", "IndexTest#second"),
                selectedAfterRaisingThePrice());
    }

    @Test
    void aFieldReaderIsSelectedWhenTheValueWasInitializedOutsideAnyTest() throws Exception {
        call("PriceReaders", "doubled"); // a field initializer of some test class
        test("LaterTest#readsTheList", () -> call("PriceReaders", "total"));
        test("MuchLaterTest#readsTheIndex", () -> call("PriceReaders", "doubled"));
        test("FloorTest#reads", () -> call("PriceReaders", "floor"));

        assertEquals(
                Set.of("LaterTest#readsTheList", "MuchLaterTest#readsTheIndex"),
                selectedAfterRaisingThePrice());
    }

    @Test
    void aChangeToTheMethodTheControlReadsSelectsOnlyTheControl() throws Exception {
        // The same class holds rate and floor: a reader of one is not a reader of the other
        test("PriceTest#reads", () -> call("PriceReaders", "total"));
        test("FloorTest#first", () -> call("PriceReaders", "floor"));
        test("FloorTest#second", () -> call("PriceReaders", "floor"));

        assertEquals(
                Set.of("FloorTest#first", "FloorTest#second"),
                selectedAfter("PriceRule", c -> withReturnValue(c, "floor", 1, 2)));
    }

    // ---- Code that runs outside the test window ----------------------------------------------

    @Test
    void whatRunsBetweenTestsBelongsToTheTestsOfTheClassThatFollows() throws Exception {
        test("FirstTest#only", () -> call("Unrelated", "rest"));
        // JUnit constructs the test instance (and runs @BeforeAll) before it reports the start
        Object scale = construct("Scale", 10);
        test("ScaleTest#reads", () -> invoke(scale, "read"));
        Object second = construct("Scale", 12);
        test("ScaleTest#readsAgain", () -> invoke(second, "read"));
        test("ScaleTest$Nested#inner", () -> invoke(second, "read"));
        test("LastTest#only", () -> call("Unrelated", "rest"));

        Map<String, Witness> w = witnesses();
        for (String t : List.of("ScaleTest#reads", "ScaleTest#readsAgain", "ScaleTest$Nested#inner")) {
            assertTrue(w.get(t).atoms.contains("M:com/demo/cached/Scale#<init>(I)V"), t + ": the constructor ran for it");
            assertTrue(w.get(t).atoms.contains(RATE), t + ": and so did what the constructor called");
        }
        assertFalse(w.get("FirstTest#only").atoms.contains(RATE), "earlier class");
        assertFalse(w.get("LastTest#only").atoms.contains(RATE), "a later class does not inherit another class's fixture");
        assertEquals(
                Set.of("ScaleTest#reads", "ScaleTest#readsAgain", "ScaleTest$Nested#inner"),
                selectedAfterChangingRate());
    }

    @Test
    void whatTestDiscoveryRanBelongsToEveryTestOfThePlan() throws Exception {
        // Under the JUnit Platform one plan holds every class of the worker; a JUnit 4
        // @Parameters method of each of them runs before the first test starts
        construct("Scale", 1);
        AxiomProbes.beginPlan();
        test("FirstParamTest#row0", () -> call("Unrelated", "rest"));
        test("SecondParamTest#row0", () -> call("Unrelated", "rest"));
        AxiomProbes.endPlan();
        AxiomProbes.beginPlan();
        test("NextPlanTest#only", () -> call("Unrelated", "rest"));
        AxiomProbes.endPlan();

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("FirstParamTest#row0").atoms.contains(RATE));
        assertTrue(w.get("SecondParamTest#row0").atoms.contains(RATE));
        assertFalse(w.get("NextPlanTest#only").atoms.contains(RATE));
    }

    @Test
    void aLookupMadeOutsideTheTestWindowIsNotLost() throws Exception {
        // Before: taints and lookups were only recorded while a test ran
        AxiomProbes.recordTaint("ENV_VAR_LOOKUP:com/demo/SomeTest#<clinit>");
        test("SomeTest#reads", () -> call("Unrelated", "rest"));
        test("LaterTest#reads", () -> call("Unrelated", "rest"));

        Map<String, Witness> w = witnesses();
        assertEquals(Set.of("ENV_VAR_LOOKUP:com/demo/SomeTest#<clinit>"), w.get("SomeTest#reads").taints);
        assertTrue(w.get("LaterTest#reads").taints.isEmpty());
    }

    // ---- kotlin.Lazy ---------------------------------------------------------------------------

    @Test
    void aLaterReaderOfALazyDependsOnWhatItsInitializerRan() throws Exception {
        test("LazyTest#first", () -> call("LazyTable", "second"));
        test("LazyTest#second", () -> call("LazyTable", "first"));
        test("UnrelatedTest#rest", () -> call("Unrelated", "rest"));

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("LazyTest#second").atoms.contains(RATE), w.get("LazyTest#second").atoms.toString());
        assertTrue(w.get("LazyTest#second").taints.isEmpty());
        assertEquals(Set.of("LazyTest#first", "LazyTest#second"), selectedAfterChangingRate());
    }

    @Test
    void aLazyOfOneInstanceSaysNothingAboutTheLazyOfAnother() throws Exception {
        // Same call site of Lazy.getValue(), a new lazy per test instance: nothing is shared
        test("HolderTest#weight", () -> {
            Object holder = construct("LazyHolder", false);
            invoke(holder, "value");
            invoke(holder, "value");
        });
        test("HolderTest#rest", () -> {
            Object holder = construct("LazyHolder", true);
            invoke(holder, "value");
            invoke(holder, "value");
        });

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("HolderTest#weight").atoms.contains(RATE));
        assertTrue(w.get("HolderTest#rest").atoms.contains(REST_SECONDS));
        assertFalse(w.get("HolderTest#rest").atoms.contains(RATE), "its own lazy never called rate");
    }

    @Test
    void aLazyKeptAcrossTestsIsFollowedPerInstance() throws Exception {
        Object[] shared = new Object[1];
        test("SharedHolderTest#creates", () -> {
            shared[0] = construct("LazyHolder", false);
            invoke(shared[0], "value");
        });
        test("SharedHolderTest#reads", () -> invoke(shared[0], "value"));

        assertTrue(witnesses().get("SharedHolderTest#reads").atoms.contains(RATE));
    }

    @Test
    void aLazyThatThrowsInsideAStaticInitializerHidesNothingThatRanAfterIt() throws Exception {
        test("RecoveringTest#first", () -> call("RecoveringInit", "value"));
        test("RecoveringTest#second", () -> call("RecoveringInit", "value"));

        Witness second = witnesses().get("RecoveringTest#second");
        assertTrue(second.atoms.contains(RATE), second.atoms.toString());
        assertTrue(second.taints.isEmpty(), "the initializer itself returned normally: " + second.taints);
    }

    // ---- Static fields written outside a static initializer -------------------------------------

    @Test
    void aReaderOfAMemoizedStaticInheritsTheWitnessOfTheTestThatFilledIt() throws Exception {
        test("MemoTest#fills", () -> call("Memo", "get"));
        test("MemoTest#reads", () -> call("Memo", "get"));
        test("MemoTest#setsItsOwn", () -> {
            call("Memo", "set", 1.0);
            call("Memo", "get");
        });

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("MemoTest#reads").atoms.contains(RATE), "the cached value came from rate");
        assertTrue(w.get("MemoTest#reads").atoms.contains("M:com/demo/cached/Memo#get()D"));
        assertFalse(w.get("MemoTest#setsItsOwn").atoms.contains(RATE), "it wrote the field before reading it");
        assertEquals(Set.of("MemoTest#fills", "MemoTest#reads"), selectedAfterChangingRate());
    }

    @Test
    void aStaticFilledByAFixtureIsCarriedToReadersInOtherClasses() throws Exception {
        call("Memo", "get"); // @BeforeAll of MemoTest
        test("MemoTest#reads", () -> call("Memo", "get"));
        test("ElsewhereTest#reads", () -> call("Memo", "get"));

        Map<String, Witness> w = witnesses();
        assertTrue(w.get("MemoTest#reads").atoms.contains(RATE));
        assertTrue(w.get("ElsewhereTest#reads").atoms.contains(RATE));
    }

    // ---- When it cannot be known: never skip --------------------------------------------------

    @Test
    void aTestThatEndsWhileAnInitializerStillRunsLeavesItsReadersUnsealed() throws Exception {
        Class<?> gate = loader.loadClass(PKG + "SlowInit$Gate");
        CountDownLatch entered = (CountDownLatch) gate.getField("ENTERED").get(null);
        CountDownLatch release = (CountDownLatch) gate.getField("RELEASE").get(null);
        Thread[] background = new Thread[1];
        test("AsyncTest#startsBackgroundWork", () -> {
            background[0] = new Thread(() -> {
                try {
                    call("SlowInit", "value");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            background[0].start();
            entered.await();
        });
        release.countDown();
        background[0].join();
        test("LaterTest#readsIt", () -> call("SlowInit", "value"));

        Witness later = witnesses().get("LaterTest#readsIt");
        assertEquals(Set.of("INITIALIZER_END_NOT_SEEN:class com/demo/cached/SlowInit"), later.taints);
        assertFalse(later.sealed, "what the rest of the initializer ran was not recorded for anyone");
    }

    @Test
    void aTestReportedTwiceIsOneSealedTest() throws Exception {
        // The RunNotifier hook and the JUnit Platform listener both report a JUnit 4 test that
        // runs under the vintage engine, one inside the other and not always under the same id
        AxiomProbes.beginTest(PKG + "VintageTest#sameId");
        AxiomProbes.beginTest(PKG + "VintageTest#sameId");
        call("RateFormula", "rate", 1);
        AxiomProbes.endTest(PKG + "VintageTest#sameId", true, 1L);
        AxiomProbes.endTest(PKG + "VintageTest#sameId", true, 1L);

        AxiomProbes.beginTest(PKG + "VintageTest#row[0]");
        AxiomProbes.beginTest(PKG + "VintageTest#row");
        call("RateFormula", "rate", 1);
        AxiomProbes.endTest(PKG + "VintageTest#row[0]", true, 1L);
        AxiomProbes.endTest(PKG + "VintageTest#row", true, 1L);
        test("AfterTest#alone", () -> call("Unrelated", "rest"));

        List<String> lines = Files.readAllLines(witnessFile, StandardCharsets.UTF_8);
        assertEquals(1, lines.stream().filter(l -> l.contains("VintageTest#sameId")).count(), "one record for one id");
        Map<String, Witness> w = witnesses();
        for (String id : List.of("VintageTest#sameId", "VintageTest#row[0]", "VintageTest#row")) {
            assertTrue(w.get(id).sealed, id + ": " + w.get(id).taints);
            assertTrue(w.get(id).atoms.contains(RATE), id);
        }
        assertFalse(w.get("AfterTest#alone").atoms.contains(RATE), "the window closed with the second finish");
    }

    @Test
    void testsThatOverlapOnDifferentThreadsAreUnsealed() throws Exception {
        // junit.jupiter.execution.parallel.enabled: two tests share the probes of one JVM
        AxiomProbes.beginTest(PKG + "ParallelTest#a");
        Thread other = new Thread(() -> AxiomProbes.beginTest(PKG + "ParallelTest#b"));
        other.start();
        other.join();
        call("RateFormula", "rate", 1);
        AxiomProbes.endTest(PKG + "ParallelTest#a", true, 1L);
        AxiomProbes.endTest(PKG + "ParallelTest#b", true, 1L);
        test("AfterTest#alone", () -> call("Unrelated", "rest"));

        Map<String, Witness> w = witnesses();
        assertEquals(Set.of("CONCURRENT_TESTS"), w.get("ParallelTest#a").taints);
        assertEquals(Set.of("CONCURRENT_TESTS"), w.get("ParallelTest#b").taints);
        assertTrue(w.get("ParallelTest#b").atoms.contains(RATE), "whichever of them ran it");
        assertTrue(w.get("AfterTest#alone").sealed);
    }

    @Test
    void aFinishWithoutAStartIsUnsealed() throws Exception {
        AxiomProbes.endTest(PKG + "OddRunnerTest#finishedOnly", true, 1L);
        assertEquals(Set.of("TEST_START_NOT_SEEN"), witnesses().get("OddRunnerTest#finishedOnly").taints);
    }

    @Test
    void aStaticReadThroughASubclassInheritsTheWitnessOfItsWriter() throws Exception {
        // GETSTATIC SharedRateReader.cached resolves to the field SharedRate declares
        test("SharedTest#fills", () -> call("SharedRate", "fill"));
        test("SharedTest#readsThroughTheSubclass", () -> call("SharedRateReader", "read"));

        assertTrue(witnesses().get("SharedTest#readsThroughTheSubclass").atoms.contains(RATE));
        assertEquals(Set.of("SharedTest#fills", "SharedTest#readsThroughTheSubclass"), selectedAfterChangingRate());
    }

    @Test
    void aStaticInitializerThatFillsAnotherClassesFieldIsItsWriter() throws Exception {
        test("InstallerTest#installs", () -> call("RegistryInstaller", "install"));
        test("RegistryTest#reads", () -> call("Registry", "get"));

        assertTrue(witnesses().get("RegistryTest#reads").atoms.contains(RATE));
        assertEquals(Set.of("InstallerTest#installs", "RegistryTest#reads"), selectedAfterChangingRate());
    }

    @Test
    void aLazyStillComputingWhenItsTestEndedIsFollowedByLaterReaders() throws Exception {
        Class<?> gate = loader.loadClass(PKG + "SlowLazy$Gate");
        CountDownLatch entered = (CountDownLatch) gate.getField("ENTERED").get(null);
        CountDownLatch release = (CountDownLatch) gate.getField("RELEASE").get(null);
        Object holder = construct("SlowLazy");
        Thread[] background = new Thread[1];
        test("SlowLazyTest#startsIt", () -> {
            background[0] = new Thread(() -> {
                try {
                    invoke(holder, "value");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            background[0].start();
            entered.await();
        });
        release.countDown();
        background[0].join();
        test("SlowLazyTest#readsIt", () -> invoke(holder, "value"));

        // What the rest of the initializer ran was recorded for no test: never skipped
        Witness reader = witnesses().get("SlowLazyTest#readsIt");
        assertTrue(reader.atoms.contains(RATE), reader.atoms.toString());
        assertFalse(reader.sealed, reader.taints.toString());
    }

    @Test
    void aHitSetJustAfterItsTestEndedGoesToTheTestsThatFollow() throws Exception {
        test("LateTest#runsRate", () -> call("RateFormula", "rate", 1));
        test("LateTest#rest", () -> call("Unrelated", "rest"));
        // A thread of LateTest#rest read the probe array before the test ended and set its hit after
        setProbe("testBits", RATE);
        test("LateTest#next", () -> call("Unrelated", "rest"));

        assertFalse(witnesses().get("LateTest#rest").atoms.contains(RATE));
        assertTrue(witnesses().get("LateTest#next").atoms.contains(RATE));
    }

    @Test
    void aHitSetJustAfterItsTestStartedBelongsToThatTest() throws Exception {
        test("LateTest#runsRate", () -> call("RateFormula", "rate", 1));
        // A thread read the gap's probe array before the test started and set its hit after
        test("LateTest#rest", () -> {
            call("Unrelated", "rest");
            setProbe("gapBits", RATE);
        });
        test("LateTest#next", () -> call("Unrelated", "rest"));

        assertTrue(witnesses().get("LateTest#rest").atoms.contains(RATE));
        assertFalse(witnesses().get("LateTest#next").atoms.contains(RATE));
    }

    @Test
    void aPlanThatMayRunTestsInParallelTaintsEveryWitness() throws Exception {
        AxiomProbes.beginPlan();
        AxiomProbes.markConcurrent();
        test("ParallelClassTest#a", () -> call("Unrelated", "rest"));
        AxiomProbes.endPlan();
        assertEquals(Set.of("CONCURRENT_TESTS"), witnesses().get("ParallelClassTest#a").taints);
    }

    @Test
    void aParallelPlanLeavesCumulativeWitnessesSealed() throws Exception {
        // One JVM per class, and a class's fixtures are kept wherever they ran
        AxiomProbes.setCumulative(true);
        AxiomProbes.beginPlan();
        AxiomProbes.markConcurrent();
        test("ParallelClassTest#a", () -> call("Unrelated", "rest"));
        AxiomProbes.endPlan();
        assertTrue(witnesses().get("ParallelClassTest#a").sealed);
    }

    /** Sets the probe of an atom that already has an id in one of the recorder's probe arrays. */
    private static void setProbe(String array, String atom) throws Exception {
        var ids = AxiomProbes.class.getDeclaredField("idToAtom");
        ids.setAccessible(true);
        String[] atoms = (String[]) ids.get(null);
        int id = Arrays.asList(atoms).indexOf(atom);
        assertTrue(id >= 0, atom + " has no id");
        var bits = AxiomProbes.class.getDeclaredField(array);
        bits.setAccessible(true);
        ((boolean[]) bits.get(null))[id] = true;
    }

    // ---- State held anywhere else: -Daxiom.isolation=class -------------------------------------

    /** An earlier test leaves a value in a singleton's map and in a system property; a later one reads them. */
    private void warmThenRead() throws Exception {
        test("WarmTest#warm", () -> {
            call("RateCache", "warm", 4);
            call("RateCache", "publish", 4);
        });
        test("WarmTest#readsTheMap", () -> call("RateCache", "cached", 4));
        test("WarmTest#readsTheProperty", () -> call("RateCache", "published"));
    }

    @Test
    void withoutCumulativeWitnessesStateHeldInsideObjectsIsNotFollowed() throws Exception {
        // The limit that -Daxiom.isolation=jvm keeps, measured by `axiom audit`
        warmThenRead();
        assertEquals(Set.of("WarmTest#warm"), selectedAfterChangingRate());
    }

    @Test
    void cumulativeWitnessesHoldWhatEveryEarlierTestOfTheJvmRan() throws Exception {
        AxiomProbes.setCumulative(true);
        call("Unrelated", "rest"); // before the first test: a field initializer of the test class
        warmThenRead();

        Map<String, Witness> w = witnesses();
        for (String reader : List.of("WarmTest#readsTheMap", "WarmTest#readsTheProperty")) {
            assertTrue(w.get(reader).atoms.contains(RATE), reader + " reads what rate computed");
            assertTrue(w.get(reader).atoms.contains("M:com/demo/cached/Unrelated#rest()D"), reader);
            assertTrue(w.get(reader).sealed, reader);
        }
        assertFalse(w.get("WarmTest#warm").atoms.contains("M:com/demo/cached/RateCache#cached(I)D"),
                "only what ran before a test is added to it");
        assertEquals(Set.of("WarmTest#warm", "WarmTest#readsTheMap", "WarmTest#readsTheProperty"),
                selectedAfterChangingRate());
    }

    @Test
    void cumulativeWitnessesKeepEarlierClassesWhenTheJvmRunsMoreThanOne() throws Exception {
        // The build set forkEvery itself: a second class in the JVM must still see the first
        AxiomProbes.setCumulative(true);
        test("WarmTest#warm", () -> call("RateCache", "warm", 4));
        test("OtherClassTest#readsTheMap", () -> call("RateCache", "cached", 4));
        assertTrue(witnesses().get("OtherClassTest#readsTheMap").atoms.contains(RATE));
    }

    @Test
    void cumulativeWitnessesKeepWhatDiscoveryRanForALaterPlan() throws Exception {
        AxiomProbes.setCumulative(true);
        AxiomProbes.beginPlan();
        test("FirstPlanTest#a", () -> call("Unrelated", "rest"));
        AxiomProbes.endPlan();
        call("RateCache", "warm", 4); // discovery of the second plan: a @Parameters method
        AxiomProbes.beginPlan();
        AxiomProbes.endPlan();
        AxiomProbes.beginPlan();
        test("ThirdPlanTest#readsTheMap", () -> call("RateCache", "cached", 4));
        AxiomProbes.endPlan();
        assertTrue(witnesses().get("ThirdPlanTest#readsTheMap").atoms.contains(RATE));
    }

    // ---- Harness -------------------------------------------------------------------------------

    private interface Body {
        void run() throws Exception;
    }

    /** One test, the way the JUnit hooks report it. */
    private void test(String id, Body body) throws Exception {
        AxiomProbes.beginTest(PKG + id);
        try {
            body.run();
        } finally {
            AxiomProbes.endTest(PKG + id, true, 1L);
        }
    }

    private Object call(String cls, String method, Object... args) throws Exception {
        Class<?> c = loader.loadClass(PKG + cls);
        for (var m : c.getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                return unwrap(() -> m.invoke(null, args));
            }
        }
        throw new NoSuchMethodException(cls + "#" + method);
    }

    private Object construct(String cls, Object... args) throws Exception {
        var ctor = loader.loadClass(PKG + cls).getConstructors()[0];
        return unwrap(() -> ctor.newInstance(args));
    }

    private static Object invoke(Object target, String method) throws Exception {
        var m = target.getClass().getMethod(method);
        return unwrap(() -> m.invoke(target));
    }

    private interface Reflective {
        Object run() throws ReflectiveOperationException;
    }

    private static Object unwrap(Reflective call) throws Exception {
        try {
            return call.run();
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }

    private record Witness(Set<String> atoms, Set<String> taints, boolean sealed) {}

    /** The recorded witnesses by test id, without the fixture package. */
    private Map<String, Witness> witnesses() throws IOException {
        Map<String, Witness> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(witnessFile, StandardCharsets.UTF_8)) {
            String id = between(line, "\"test\":\"", "\"").substring(PKG.length());
            out.put(id, new Witness(array(line, "atoms"), array(line, "taints"), line.contains("\"sealed\":true")));
        }
        return out;
    }

    private static String between(String s, String start, String end) {
        int a = s.indexOf(start) + start.length();
        return s.substring(a, s.indexOf(end, a));
    }

    private static Set<String> array(String line, String field) {
        String body = between(line, "\"" + field + "\":[", "]");
        Set<String> out = new TreeSet<>();
        if (body.isEmpty()) return out;
        for (String item : body.substring(1, body.length() - 1).split("\",\"")) out.add(item);
        return out;
    }

    /** Doubles the slope in {@code RateFormula.rate} and asks which tests must run. */
    private Set<String> selectedAfterChangingRate() throws IOException {
        return selectedAfter("RateFormula", CachedStateWitnessTest::withDoubledSlope);
    }

    /** Changes what {@code PriceRule.rate} returns from 7 to 8 and asks which tests must run. */
    private Set<String> selectedAfterRaisingThePrice() throws IOException {
        return selectedAfter("PriceRule", c -> withReturnValue(c, "rate", 7, 8));
    }

    /**
     * Snapshots the recorded witnesses against the fixture classes, then replaces one class
     * with a changed version of itself and asks which tests must run.
     */
    private Set<String> selectedAfter(String changedClass, UnaryOperator<byte[]> change) throws IOException {
        Path repo = temp.resolve("repo");
        Path classes = repo.resolve("stats/build/classes/java/main/com/demo/cached");
        Files.createDirectories(classes);
        for (String name : FIXTURES) {
            Files.write(classes.resolve(name + ".class"), classBytes(PKG + name));
        }
        Path golden = temp.resolve("golden.axg");
        AxiomMain.runSnapshot(repo, witnessFile, golden, "android");
        assertEquals(Set.of(), AxiomMain.computeSelection(repo, golden, "android").toRun(), "nothing changed yet");

        byte[] original = classBytes(PKG + changedClass);
        byte[] changed = change.apply(original);
        assertFalse(Arrays.equals(original, changed), "the change did not change " + changedClass);
        Files.write(classes.resolve(changedClass + ".class"), changed);
        Set<String> selected = new TreeSet<>();
        for (String id : AxiomMain.computeSelection(repo, golden, "android").toRun()) {
            selected.add(id.substring(PKG.length()));
        }
        return selected;
    }

    /** The class with {@code method} returning {@code to} instead of the small int constant {@code from}. */
    static byte[] withReturnValue(byte[] classFile, String method, int from, int to) {
        ClassReader cr = new ClassReader(classFile);
        ClassWriter cw = new ClassWriter(cr, 0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (!method.equals(name)) return mv;
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitInsn(int opcode) {
                        // javac loads -1..5 with ICONST_x and other small ints with BIPUSH
                        if (from >= 0 && from <= 5 && opcode == Opcodes.ICONST_0 + from) super.visitIntInsn(Opcodes.BIPUSH, to);
                        else super.visitInsn(opcode);
                    }

                    @Override
                    public void visitIntInsn(int opcode, int operand) {
                        super.visitIntInsn(opcode, opcode == Opcodes.BIPUSH && operand == from ? to : operand);
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }

    private static byte[] withDoubledSlope(byte[] formula) {
        ClassReader cr = new ClassReader(formula);
        ClassWriter cw = new ClassWriter(cr, 0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                if (!"rate".equals(name)) return mv;
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        super.visitLdcInsn(Double.valueOf(3.0).equals(value) ? Double.valueOf(6.0) : value);
                    }
                };
            }
        }, 0);
        return cw.toByteArray();
    }

    static byte[] classBytes(String className) throws IOException {
        String resource = "/" + className.replace('.', '/') + ".class";
        try (InputStream in = CachedStateWitnessTest.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("no class file for " + className);
            return in.readAllBytes();
        }
    }

    /** Defines the fixture classes itself, instrumented; everything else comes from the test class path. */
    private static final class InstrumentingLoader extends ClassLoader {
        private final AxiomClassTransformer transformer = new AxiomClassTransformer(List.of("com/demo/cached/"), false);
        private final List<String> defined = new ArrayList<>();

        InstrumentingLoader() {
            super(CachedStateWitnessTest.class.getClassLoader());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(PKG)) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try {
                        byte[] raw = classBytes(name);
                        byte[] instrumented = transformer.transform(this, name.replace('.', '/'), null, null, raw);
                        if (instrumented == null) throw new ClassNotFoundException(name + " was not instrumented");
                        c = defineClass(name, instrumented, 0, instrumented.length);
                        defined.add(name);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }
    }
}
