package dev.axiom.apksim;

import static org.junit.jupiter.api.Assertions.*;

import dev.axiom.cli.AxiomMain;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ApksimCliTest {
    @TempDir Path root;
    Path deps, golden, inventory, report, baseline, filter, results, xml;

    static final String RECORDING = """
            {"version":1, "tests":{"A#one":[0],"A#two[0]":[1],"Gone#old":[1],"C#crash":[]},
             "classes":["app/Home","app/Other"],"sources":{"Home.kt":[0]},"named":0.5}
            """;
    static final String SUITE = "A#one\nA#two[0]\nC#crash\nNew#test\n";
    static final String FIRST = """
            <testsuite tests="2"><testcase classname="A" name="one" time="0.100"/>
            <testcase classname="A" name="two[0]" time="0.250"/></testsuite>
            """;
    static final String SECOND = """
            <testsuites><testsuite><testcase classname="C" name="crash" time="1"/>
            <testcase classname="New" name="test"/></testsuite></testsuites>
            """;

    @BeforeEach void fixture() throws Exception {
        Path build = Files.createDirectories(root.resolve("build/classes"));
        try (var in = ApksimBridge.class.getResourceAsStream("ApksimBridge.class")) {
            Files.copy(in, build.resolve("ApksimBridge.class"));
        }
        golden = root.resolve("base.axg");
        AxiomMain.runSnapshot(root, Files.createDirectory(root.resolve("witness")), golden, "android");
        String store = Files.readString(golden);
        int count = AxiomMain.readGolden(golden).atoms().size();
        Files.writeString(golden, store.replaceFirst("V4 " + count + " 0", "V4 " + (count + 1) + " 0"));
        Files.writeString(golden, "A\tH:app/Home\told\n", java.nio.file.StandardOpenOption.APPEND);
        deps = Files.writeString(root.resolve("deps.json"), RECORDING);
        inventory = Files.writeString(root.resolve("ids"), SUITE);
        report = root.resolve("report.json");
        baseline = root.resolve("baseline.json");
        filter = root.resolve("filter");
        results = root.resolve("results.json");
        xml = Files.createDirectory(root.resolve("shards"));
    }

    private void bind() throws Exception {
        assertEquals(0, AxiomMain.runCli("apksim-baseline", "--golden", golden.toString(), "--deps", deps.toString(),
                "--base-revision", "base", "--target", "android", "--variant", "debug", "--out", baseline.toString()));
    }

    private ApksimCli.Report select(String... options) throws Exception {
        var args = new ArrayList<>(List.of("apksim-select", "--repo", root.toString(), "--golden", golden.toString(),
                "--deps", deps.toString(), "--target", "android", "--inventory", inventory.toString(),
                "--out", filter.toString(), "--report", report.toString(), "--target-revision", "head"));
        if (Files.exists(baseline)) args.addAll(List.of("--baseline", baseline.toString(), "--base-revision", "base",
                "--variant", "debug"));
        args.addAll(List.of(options));
        assertEquals(0, AxiomMain.runCli(args.toArray(String[]::new)));
        return ApksimInputs.read(report, ApksimCli.Report.class);
    }

    private ApksimVerifier.Result verify(int code, String... options) throws Exception {
        var args = new ArrayList<>(List.of("apksim-verify", "--xml", xml.toString(), "--report", report.toString(),
                "--target-revision", "head", "--out", results.toString()));
        args.addAll(List.of(options));
        assertEquals(code, AxiomMain.runCli(args.toArray(String[]::new)));
        return ApksimInputs.read(results, ApksimVerifier.Result.class);
    }

    @Test void bindsBothArtifactsAndExpectedIdentity() throws Exception {
        bind();
        var r = select();
        assertEquals("VALIDATED", r.baselineStatus());
        assertEquals(Set.of("app/Home"), r.changedClasses());
        assertEquals(Set.of("A#one", "C#crash", "New#test"), r.selected());
        assertEquals(Set.of("C#crash", "New#test"), r.unrecorded());
        assertEquals(Set.of("A#two[0]"), r.skipped());
        assertEquals("A#one,C#crash,New#test", Files.readString(filter));
        assertThrows(IOException.class, () -> select("--variant", "release"));
        assertThrows(IOException.class, () -> select("--base-revision", "different"));
        assertThrows(IOException.class, () -> select("--target", "desktop"));
        Files.writeString(deps, RECORDING + " ");
        assertThrows(IOException.class, this::select);
        Files.writeString(deps, RECORDING);
        Files.writeString(golden, "corrupt");
        assertThrows(IOException.class, this::select);
    }

    @Test void packedStoreSkipsWitnessExpansionButChecksTheGzipTrailer() throws Exception {
        Files.writeString(golden, Files.readString(golden).replaceFirst(" 0\n", " 1\n"));
        Files.writeString(golden, "T\tX#test\t1\t1\t10\tH:app/Home,H:external\n",
                java.nio.file.StandardOpenOption.APPEND);
        Path packed = root.resolve("base.axb");
        AxiomMain.runCli("pack", "--golden", golden.toString(), "--out", packed.toString());
        assertEquals(AxiomMain.readGolden(packed).atoms(), ApksimBridge.goldenAtoms(packed));
        golden = packed;
        assertEquals(Set.of("A#two[0]"), select().skipped());
        Files.write(packed, Arrays.copyOf(Files.readAllBytes(packed), (int) Files.size(packed) - 1));
        assertThrows(IOException.class, this::select);
    }

    @Test void escapedParameterizedFilterKeepsOneMethod() {
        String id = "A#one[0: x, y\\z]";
        assertEquals("A#one[0: x\\, y\\\\z]",
                ApksimBridge.formatAmInstrumentClassArg(Set.of(id), Set.of(id, "A#two")));
    }

    @Test void rejectsBadInputBeforeProducingAFilter() throws Exception {
        for (String bad : List.of("{}", RECORDING.substring(0, RECORDING.length() - 4), RECORDING + "{}",
                RECORDING.replace("version\":1", "version\":2"), RECORDING.replace("[1]", "[2]"),
                RECORDING.replace("[1]", "[-1]"), RECORDING.replace("[1]", "[0.5]"),
                RECORDING.replace("[1]", "[\"1\"]"), RECORDING.replace("Home.kt\":[0]", "Home.kt\":[3]"),
                RECORDING.replace("Gone#old", "A#one"), RECORDING.replace("A#one", "invalid"),
                "{\"version\":1,\"classes\":[],\"tests\":{}}")) {
            Files.writeString(deps, bad);
            assertThrows(IOException.class, this::select, bad);
            assertFalse(Files.exists(filter));
        }
        Files.delete(deps);
        assertThrows(IOException.class, this::select);
        Files.writeString(deps, RECORDING);
        Files.writeString(inventory, "");
        assertThrows(IOException.class, this::select);
        Files.writeString(inventory, SUITE);
        Files.writeString(golden, "corrupt");
        assertThrows(IOException.class, this::select);
    }

    @Test void legacyIsExplicitAndGzipIsDetectedByContent() throws Exception {
        Files.writeString(deps, RECORDING.replace("\"version\":1,", ""));
        assertEquals("UNVERIFIED", select().baselineStatus());
        assertThrows(IOException.class, this::bind);
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(deps))) {
            gzip.write(RECORDING.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        bind();
        assertEquals("VALIDATED", select().baselineStatus());
        byte[] bytes = Files.readAllBytes(deps);
        Files.write(deps, Arrays.copyOf(bytes, bytes.length - 4));
        assertThrows(IOException.class, () -> ApksimBridge.readDeps(deps));
    }

    @Test void offlineReportWithoutCurrentInventoryCannotCertifyCompleteness() throws Exception {
        assertEquals(0, AxiomMain.runCli("apksim-select", "--repo", root.toString(), "--golden", golden.toString(),
                "--deps", deps.toString(), "--report", report.toString(), "--target-revision", "head"));
        assertFalse(Files.exists(filter));
        Files.writeString(xml.resolve("all.xml"), "<testsuites>" + FIRST
                + SECOND.replace("New", "Gone").replace("name=\"test\"", "name=\"old\"") + "</testsuites>");
        var result = verify(1, "--strict");
        assertTrue(result.missing().isEmpty());
        assertTrue(result.unexpected().isEmpty());
        assertFalse(result.complete());
        assertFalse(result.safe());
    }

    @Test void noChangeStillSelectsUnknownAndEmptyRecordings() throws Exception {
        AxiomMain.runSnapshot(root, root.resolve("witness"), golden, "android");
        assertEquals(Set.of("C#crash", "New#test"), select().selected());
        Files.writeString(inventory, "A#one\nA#two[0]\n");
        assertTrue(select().selected().isEmpty());
        assertEquals("", Files.readString(filter));
        Files.delete(root.resolve("build/classes/ApksimBridge.class"));
        assertThrows(IOException.class, this::select);
    }

    @Test void requiredAndBudgetNeverTrimImpact() throws Exception {
        Path required = Files.writeString(root.resolve("smoke"), "A#one\nA#two[0]\nA#one\n");
        Path times = Files.writeString(root.resolve("history"), "A#one\t10\nA#two[0]\t20\nC#crash\t0\nNew#test\t5\n");
        var r = select("--required", required.toString(), "--max-cases", "4", "--max-time-ms", "35",
                "--durations", times.toString());
        assertEquals("FITS", r.plan().budgetStatus());
        assertEquals(35, r.plan().knownTimeMs());
        assertEquals(Set.of("A#two[0]"), r.skipped());
        assertEquals(4, r.plan().tests().size());
        assertTrue(r.plan().notPlanned().isEmpty());
        assertEquals("A,C#crash,New#test", Files.readString(filter));
        var over = select("--required", required.toString(), "--max-cases", "1", "--max-time-ms", "30",
                "--durations", times.toString()).plan();
        assertEquals("OVER", over.budgetStatus());
        assertEquals(3, over.excessCases());
        assertEquals(5, over.minimumExcessMs());
        assertEquals(r.plan().tests(), over.tests());
        Files.writeString(times, "A#one\t10\n");
        var partial = select("--max-time-ms", "50", "--durations", times.toString()).plan();
        assertEquals("UNKNOWN", partial.budgetStatus());
        assertEquals(Set.of("C#crash", "New#test"), partial.unknownDurations());
        assertEquals(Set.of("A#two[0]"), partial.notPlanned());
        for (String bad : List.of("A#one\textra\t10", "A#one\tNaN", "A#one\t1\nA#one\t2")) {
            Files.writeString(times, bad);
            assertThrows(IOException.class, () -> select("--durations", times.toString()));
        }
        assertThrows(IOException.class, () -> select("--max-cases", "-1"));
        Files.writeString(required, "Absent#smoke");
        assertThrows(IOException.class, () -> select("--required", required.toString()));
    }

    @Test void overBudgetFallbackIncludesNewAndExcludesRetiredIds() throws Exception {
        Path diff = Files.writeString(root.resolve("patch"), "diff --git a/build.gradle.kts b/build.gradle.kts\n");
        var r = select("--strict-build-files", "--diff-file", diff.toString(), "--max-cases", "0");
        assertTrue(r.fullSuiteFallback());
        assertTrue(r.fallbackReason().startsWith("BUILD_FILE_CHANGE"));
        assertEquals(Set.copyOf(SUITE.lines().toList()), r.selected());
        assertEquals(r.selected(), r.plan().tests());
        assertEquals(4, r.plan().excessCases());
        assertTrue(r.skipped().isEmpty());
        Files.writeString(diff, "diff --git \"a/a b/build.gradle\" \"b/a b/build.gradle\"\n");
        assertTrue(select("--strict-build-files", "--diff-file", diff.toString()).fullSuiteFallback());
        assertFalse(select("--strict-build-files=false").fullSuiteFallback());
    }

    @Test void duplicateShardIsAmbiguousAndDoesNotInflateTime() throws Exception {
        assertNull(select().plan());
        Files.writeString(xml.resolve("1.xml"), FIRST);
        Files.writeString(xml.resolve("2.xml"), SECOND);
        Path copy = Files.writeString(xml.resolve("copy.xml"), FIRST);
        var result = verify(1, "--strict");
        assertEquals(Set.of("A#one", "A#two[0]"), result.ambiguous());
        assertEquals(1000, result.summedTestMs().intValueExact());
        assertFalse(verify(0, "--strict=false").safe());
        for (String bad : List.of("-1", "abc")) {
            Files.writeString(copy, FIRST.replace("tests=\"2\"", "tests=\"" + bad + "\""));
            assertThrows(IOException.class, () -> verify(0));
        }
    }

    @Test void newlyRequiredIdWithoutInventoryIsUnrecorded() throws Exception {
        Path smoke = Files.writeString(root.resolve("smoke"), "New#test\n");
        AxiomMain.runCli("apksim-select", "--repo", root.toString(), "--golden", golden.toString(),
                "--deps", deps.toString(), "--report", report.toString(), "--target-revision", "head",
                "--required", smoke.toString());
        var r = ApksimInputs.read(report, ApksimCli.Report.class);
        assertTrue(r.selected().contains("New#test"));
        assertTrue(r.unrecorded().contains("New#test"));
        assertEquals(r.selected(), r.plan().tests());
    }

    @Test void reportsMissesEvenWhenSmokeWouldRunThemAndComparesSelectors() throws Exception {
        Path other = Files.writeString(root.resolve("other"), "A#two[0]\nC#crash\n");
        select("--required", other.toString());
        Files.writeString(xml.resolve("1.xml"), FIRST.replace("/>", "><failure/></testcase>"));
        Files.writeString(xml.resolve("2.xml"), SECOND);
        var v = verify(0, "--report-only", "--compare", other.toString(), "--wall-ms", "800");
        assertTrue(v.complete());
        assertFalse(v.safe());
        assertEquals(Set.of("A#two[0]"), v.missedFailures());
        assertEquals(Set.of("A#one"), v.caughtFailures());
        assertEquals(Set.of("C#crash"), v.comparison().overlap());
        assertEquals(v.missedFailures(), v.comparison().failuresOnlyOther());
        assertEquals(v.caughtFailures(), v.comparison().failuresOnlyAxiom());
        assertEquals(1350, v.summedTestMs().intValueExact());
        assertEquals(1100, v.summedSelectedMs().intValueExact());
        assertEquals(800, v.wallMs());
        assertEquals(Set.of("New#test"), v.missingDurations());
        verify(2, "--strict");
    }

    @Test void requiresCompleteUnambiguousEvidenceFromSameBuild() throws Exception {
        select();
        Files.writeString(xml.resolve("1.xml"), FIRST);
        assertEquals(Set.of("C#crash", "New#test"), verify(1, "--strict").missing());
        Path second = xml.resolve("2.xml");
        Files.writeString(second, SECOND.replace("name=\"test\"/>", "name=\"test\"><skipped/></testcase>"));
        assertEquals(Set.of("New#test"), verify(1, "--strict").ignored());
        Files.writeString(second, SECOND);
        assertTrue(verify(0, "--strict").safe());
        assertThrows(IOException.class, () -> verify(0, "--target-revision", "wrong"));
        Path retry = xml.resolve("retry.xml");
        Files.writeString(retry, "<testsuite><testcase classname=\"A\" name=\"two[0]\"><error/></testcase></testsuite>");
        assertEquals(Set.of("A#two[0]"), verify(1, "--strict").ambiguous());
        Files.writeString(retry, "<testsuite><testcase classname=\"X\" name=\"extra\"/></testsuite>");
        assertEquals(Set.of("X#extra"), verify(1, "--strict").unexpected());
        Files.writeString(retry, FIRST.replace("tests=\"2\"", "tests=\"3\""));
        assertFalse(verify(1, "--strict").inconsistentSuites().isEmpty());
        Files.writeString(retry, FIRST.replace("tests=\"2\"", "tests=\"2\" failures=\"1\""));
        assertFalse(verify(1, "--strict").inconsistentSuites().isEmpty());
        Files.delete(retry);
        Files.writeString(xml.resolve("1.xml"), FIRST.replace("time=\"0.250\"/>",
                "><properties><property name=\"apksim.retried\" value=\"1\"/></properties></testcase>"));
        assertEquals(Set.of("A#two[0]"), verify(1, "--strict").ambiguous());
        Files.writeString(retry, "<!DOCTYPE testsuite [<!ENTITY x SYSTEM 'file:///invalid'>]>" + FIRST);
        assertThrows(IOException.class, () -> verify(0));
    }

    @Test void promoteRemapsClassIndexesAndChecksFreshPasses() throws Exception {
        bind();
        Path out = root.resolve("next");
        Path fresh = Files.writeString(root.resolve("fresh.json"), """
                {"version":1,"classes":["app/New","app/Other"],"tests":{"A#one":[0],"C#crash":[1],"New#test":[0,1]}}
                """);
        Path status = Files.writeString(root.resolve("stamp"), "axiom-build-status 1\noutcome=success\nfinishedAtMs=" + System.currentTimeMillis());
        String[] args = {"apksim-promote", "--repo", root.toString(), "--golden", golden.toString(),
                "--deps", deps.toString(), "--baseline", baseline.toString(), "--base-revision", "base",
                "--target", "android", "--variant", "debug", "--inventory", inventory.toString(),
                "--fresh-deps", fresh.toString(), "--xml", xml.toString(), "--out", out.toString(),
                "--target-revision", "head", "--results-revision", Files.writeString(root.resolve("revision"), "head").toString(),
                "--diff-file", Files.createFile(root.resolve("diff")).toString(), "--build-status", status.toString()};
        Files.writeString(xml.resolve("second.xml"), SECOND);
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        Path first = Files.writeString(xml.resolve("first.xml"),
                "<testsuite><testcase classname='A' name='one'><failure/></testcase></testsuite>");
        assertThrows(IOException.class, () -> AxiomMain.runCli(args));
        assertFalse(Files.exists(out));
        Files.writeString(first, "<testsuite><testcase classname='A' name='one'/></testsuite>");
        assertEquals(0, AxiomMain.runCli(args));
        deps = out.resolve("deps.json");
        golden = out.resolve("golden.axb");
        var merged = ApksimBridge.readDeps(deps).testToClasses();
        assertEquals(ApksimInputs.ids(inventory), merged.keySet());
        assertEquals(Set.of("app/Other"), merged.get("A#two[0]"));
        assertEquals(Set.of("app/New"), merged.get("A#one"));
        assertEquals(ApksimInputs.Baseline.of(golden, deps, "head", "android", "debug"),
                ApksimInputs.read(out.resolve("baseline.json"), ApksimInputs.Baseline.class));
        assertTrue(ApksimBridge.select(root, golden, deps, "android").selectedTests().isEmpty());

        // With no changes, the promoted bundle can advance again without a recording.
        Path again = root.resolve("again");
        Path diff = root.resolve("diff");
        String[] replay = {"apksim-promote", "--repo", root.toString(), "--golden", golden.toString(),
                "--deps", deps.toString(), "--baseline", out.resolve("baseline.json").toString(), "--base-revision", "head",
                "--target", "android", "--variant", "debug", "--inventory", inventory.toString(),
                "--target-revision", "next", "--results-revision", Files.writeString(root.resolve("revision"), "next").toString(),
                "--diff-file", diff.toString(), "--build-status", status.toString(), "--out", again.toString()};
        Files.writeString(diff, "diff --git a/build.gradle b/build.gradle\n");
        assertThrows(IOException.class, () -> AxiomMain.runCli(replay));
        assertFalse(Files.exists(again));
        Files.writeString(diff, "");
        assertEquals(0, AxiomMain.runCli(replay));
        assertEquals(merged, ApksimBridge.readDeps(again.resolve("deps.json")).testToClasses());
    }
}
