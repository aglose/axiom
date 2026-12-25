package dev.axiom.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.axiom.cli.AxiomMain.WitnessRecord;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code axiom audit}: a test run alone must find everything it ran in its recorded witness. */
class WitnessAuditTest {

    private static final String RATE = "M:com/demo/RateFormula#rate(I)D";
    private static final String TABLE = "H:com/demo/RateTable";
    private static final Predicate<String> ALL_CODE = WitnessAudit.counted(null, List.of());

    private static WitnessRecord recorded(String id, boolean passed, boolean sealed, String... atoms) {
        return new WitnessRecord(id, passed, sealed, 10L, List.of(atoms));
    }

    private static Map<String, WitnessRecord> byId(WitnessRecord... records) {
        Map<String, WitnessRecord> out = new HashMap<>();
        for (WitnessRecord r : records) out.put(r.testId(), r);
        return out;
    }

    @Test
    void aTestThatRanCodeAloneWhichItsWitnessLacksIsAFinding() throws Exception {
        // The adopter's case: the table was built by an earlier test, this one only read it
        Map<String, WitnessRecord> shared = byId(
                recorded("TableTest#lastValue", true, true, TABLE, RATE),
                recorded("TableTest#firstValue", true, true, TABLE));
        Map<String, WitnessAudit.Isolated> alone = Map.of(
                "TableTest#lastValue", new WitnessAudit.Isolated(Set.of(TABLE, RATE), true),
                "TableTest#firstValue", new WitnessAudit.Isolated(Set.of(TABLE, RATE, "R:compose:title"), true));

        WitnessAudit.Report report = WitnessAudit.audit(
                shared, 2, List.of("TableTest#firstValue", "TableTest#lastValue"), ALL_CODE, (i, id) -> alone.get(id), 2);

        assertEquals(List.of("TableTest#firstValue", "TableTest#lastValue"), report.audited());
        assertEquals(List.of(new WitnessAudit.Finding("TableTest#firstValue", List.of(RATE))), report.findings(),
                "a resource key is not executed code and is not compared");
        assertEquals(1, report.missingAtoms());
        assertEquals(WitnessAudit.EXIT_INCOMPLETE, report.exitCode());

        ByteArrayOutputStream text = new ByteArrayOutputStream();
        WitnessAudit.print(report, new PrintStream(text, true, StandardCharsets.UTF_8));
        String printed = text.toString(StandardCharsets.UTF_8);
        assertTrue(printed.contains("2 tests run alone and compared: 1 have every atom they ran alone, 1 ran code their witness lacks (1 atoms)"), printed);
        assertTrue(printed.contains("com/demo/RateFormula"), printed);
    }

    @Test
    void aCompleteWitnessMayHoldMoreThanTheTestRanAlone() throws Exception {
        Map<String, WitnessRecord> shared = byId(recorded("T#a", true, true, TABLE, RATE, "M:com/demo/Fixture#<init>()V"));
        WitnessAudit.Report report = WitnessAudit.audit(shared, 1, List.of("T#a"), ALL_CODE,
                (i, id) -> new WitnessAudit.Isolated(Set.of(TABLE, RATE), true), 1);

        assertTrue(report.findings().isEmpty());
        assertEquals(0, report.exitCode());
    }

    @Test
    void aTestThatFailsAloneOrLeavesNoWitnessIsReportedAndNotCompared() throws Exception {
        Map<String, WitnessRecord> shared = byId(
                recorded("T#needsAnotherTest", true, true, TABLE),
                recorded("T#gone", true, true, TABLE));
        WitnessAudit.Report report = WitnessAudit.audit(shared, 2, List.of("T#gone", "T#needsAnotherTest", "T#neverRecorded"), ALL_CODE,
                (i, id) -> id.equals("T#gone") ? null : new WitnessAudit.Isolated(Set.of(TABLE, RATE), !id.equals("T#needsAnotherTest")), 3);

        assertEquals(List.of("T#needsAnotherTest"), report.failedAlone());
        assertEquals(List.of("T#gone", "T#neverRecorded"), report.notRun());
        assertTrue(report.findings().isEmpty(), "a failing run took another path: its atoms prove nothing");
        assertEquals(1, report.exitCode(), "two tests asked for were not compared");

        WitnessAudit.Report onlyFailedAlone = WitnessAudit.audit(shared, 2, List.of("T#needsAnotherTest"), ALL_CODE,
                (i, id) -> new WitnessAudit.Isolated(Set.of(TABLE), false), 1);
        assertEquals(1, onlyFailedAlone.exitCode(), "nothing was compared");
    }

    @Test
    void onlyTestsWhoseWitnessDecidesAnythingAreSampledAndTheSampleIsRepeatable() {
        Map<String, WitnessRecord> shared = new HashMap<>();
        for (int i = 0; i < 50; i++) shared.put("T#t" + i, recorded("T#t" + i, true, true, TABLE));
        shared.put("T#unsealed", recorded("T#unsealed", true, false, TABLE));
        shared.put("T#failed", recorded("T#failed", false, true, TABLE));

        List<String> candidates = WitnessAudit.candidates(shared);
        assertEquals(50, candidates.size(), "an unsealed or failed test runs on every PR whatever its witness says");
        assertFalse(candidates.contains("T#unsealed"));

        List<String> first = WitnessAudit.sample(candidates, 10, 7L);
        assertEquals(10, first.size());
        assertEquals(first, WitnessAudit.sample(new ArrayList<>(candidates), 10, 7L));
        assertFalse(first.equals(WitnessAudit.sample(candidates, 10, 8L)));
        assertEquals(candidates, WitnessAudit.sample(candidates, 500, 7L));
    }

    @Test
    void onlyCodeTheStoreHashesAndOfTheNamedPackagesCounts() {
        Predicate<String> ofStore = WitnessAudit.counted(Set.of(RATE, TABLE), List.of());
        assertTrue(ofStore.test(RATE));
        assertFalse(ofStore.test("M:android/os/Build#<clinit>()V"), "a class the store has no hash for cannot select a test");
        assertFalse(ofStore.test("R:compose:title"));

        Predicate<String> ofPackage = WitnessAudit.counted(null, WitnessAudit.packagePrefixes("com.demo; org/other/"));
        assertEquals(List.of("com/demo/", "org/other/"), WitnessAudit.packagePrefixes("com.demo; org/other/"));
        assertTrue(ofPackage.test(TABLE));
        assertTrue(ofPackage.test("M:org/other/X#y()V"));
        assertFalse(ofPackage.test("M:com/demonstration/X#y()V"));
        assertEquals("com/demo/RateFormula", WitnessAudit.classOf(RATE));
        assertEquals("com/demo/RateTable", WitnessAudit.classOf(TABLE));
    }

    @Test
    void anIsolatedRunIsOneAxiomRunWithOneWorkerThatCarriesTheRecorder(@TempDir Path temp) throws Exception {
        WitnessAudit.ForkedRunner runner = new WitnessAudit.ForkedRunner(
                Path.of("/repo/classpaths.tsv"), temp, Path.of("/axiom/libexec/axiom-agent-all.jar"),
                Path.of("/axiom/libexec/axiom-boot.jar"), List.of("com/demo/"), "-Dfoo=bar", 60L);
        List<String> cmd = runner.command(temp.resolve("ids/0.txt"), temp.resolve("witness/0.jsonl"));

        assertEquals(List.of("-cp", "/axiom/libexec/axiom-agent-all.jar", "dev.axiom.cli.AxiomMain", "run",
                "--manifest", "/repo/classpaths.tsv", "--tests", "@" + temp.resolve("ids/0.txt"), "--threads", "1"),
                cmd.subList(1, cmd.size() - 1));
        assertEquals("--worker-jvm-args=-Dfoo=bar -javaagent:/axiom/libexec/axiom-agent-all.jar=boot=/axiom/libexec/axiom-boot.jar,out="
                + temp.resolve("witness/0.jsonl") + ",loads=false,packages=com/demo/", cmd.get(cmd.size() - 1));
        assertTrue(Files.isDirectory(temp.resolve("logs")));
    }

    @Test
    void detailsListEveryMissingAtom(@TempDir Path temp) throws Exception {
        WitnessAudit.Report report = new WitnessAudit.Report(3, List.of("T#a", "T#b"),
                List.of(new WitnessAudit.Finding("T#a", List.of(TABLE, RATE))), List.of("T#c"), List.of());
        WitnessAudit.writeDetails(report, temp);

        assertEquals(List.of("# test id\tatom the test ran alone that its recorded witness lacks",
                "T#a\t" + TABLE, "T#a\t" + RATE), Files.readAllLines(temp.resolve("missing.tsv")));
        assertEquals(List.of("T#c"), Files.readAllLines(temp.resolve("failed-alone.txt")));
    }

    @Test
    void theFlagsAreCheckedBeforeAnythingRuns(@TempDir Path temp) throws Exception {
        Path manifest = Files.writeString(temp.resolve("classpaths.tsv"), "");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> WitnessAudit.run(Map.of()))
                .getMessage().contains("--manifest"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WitnessAudit.run(Map.of("manifest", manifest.toString())))
                .getMessage().contains("--golden"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WitnessAudit.run(Map.of("manifest", manifest.toString(), "golden", "g.axg", "sample", "0")))
                .getMessage().contains("--sample"));
    }
}
